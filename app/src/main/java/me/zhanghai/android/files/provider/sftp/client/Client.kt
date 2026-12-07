/*
 * Copyright (c) 2021 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.sftp.client

import java8.nio.channels.SeekableByteChannel
import me.zhanghai.android.files.provider.common.LocalWatchService
import me.zhanghai.android.files.provider.common.NotifyEntryModifiedSeekableByteChannel
import me.zhanghai.android.files.util.closeSafe
import me.zhanghai.android.files.util.findCauseByClass
import me.zhanghai.android.files.util.withInterruptCleared
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.PacketType
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.RemoteFileAccessor
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.verification.PromiscuousVerifier
import net.schmizz.sshj.userauth.UserAuthException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Collections
import java.util.EnumSet
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import java8.nio.file.Path as Java8Path

object Client {
    @Volatile
    lateinit var authenticator: Authenticator

    private const val KEEP_ALIVE_INTERVAL_SECONDS = 15
    private const val WINDOW_SIZE = 8L * 1024 * 1024

    private const val COPY_DATA_LENGTH = 32L * 1024 * 1024
    private const val COPY_DATA_TIMEOUT_MILLIS = 5L * 60 * 1000

    private val connections = mutableMapOf<Authority, Connection>()

    private val directoryFileAttributesCache =
        Collections.synchronizedMap(WeakHashMap<Path, FileAttributes>())

    @Throws(ClientException::class)
    fun access(path: Path, flags: Set<OpenMode>) {
        val file = open(path, flags, FileAttributes.EMPTY)
        try {
            file.close()
        } catch (e: IOException) {
            throw ClientException(e)
        }
    }

    // Copies a regular file on the server without transferring its data. Returns false without
    // leaving a target behind if the server can't do this.
    // @see https://datatracker.ietf.org/doc/html/draft-ietf-secsh-filexfer-extensions-00#section-7
    @Throws(ClientException::class, InterruptedIOException::class)
    fun copyData(
        source: Path,
        target: Path,
        targetFlags: Set<OpenMode>,
        targetAttributes: FileAttributes,
        listener: ((Long) -> Unit)?
    ): Boolean {
        if (target.authority != source.authority) {
            return false
        }
        val connection = getConnection(source.authority)
        if (!RemoteFileAccessor.hasServerExtension(connection.client.sftpEngine, "copy-data")) {
            return false
        }
        // The server works on one request per session at a time, so anything else on the same
        // session would be stuck behind the copy.
        val client = try {
            connection.sshClient.newSFTPClient()
        } catch (e: IOException) {
            e.printStackTrace()
            return false
        }
        var supported = true
        try {
            val engine = client.sftpEngine
            client.open(source.remotePath, EnumSet.of(OpenMode.READ)).use { sourceFile ->
                val targetFile = client.open(target.remotePath, targetFlags, targetAttributes)
                var successful = false
                try {
                    // Copied in parts to be able to report progress.
                    val size = sourceFile.length()
                    var offset = 0L
                    while (true) {
                        if (Thread.interrupted()) {
                            throw InterruptedIOException()
                        }
                        // A length of 0 copies until the end of file, which is done last because
                        // the size may be wrong or outdated.
                        val length = (size - offset).coerceIn(0, COPY_DATA_LENGTH)
                        val request = engine.newExtendedRequest("copy-data")
                            .putString(RemoteFileAccessor.getHandle(sourceFile))
                            .putUInt64(offset)
                            .putUInt64(length)
                            .putString(RemoteFileAccessor.getHandle(targetFile))
                            .putUInt64(offset)
                        try {
                            engine.request(request)
                                .retrieve(COPY_DATA_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                                .ensureStatusPacketIsOK()
                        } catch (e: SFTPException) {
                            if (offset == 0L && (e.statusCode == Response.StatusCode.OP_UNSUPPORTED
                                    || e.statusCode == Response.StatusCode.FAILURE)) {
                                // Let a regular copy find out if there's an actual problem.
                                e.printStackTrace()
                                supported = false
                                break
                            }
                            throw e
                        }
                        if (length == 0L) {
                            break
                        }
                        offset += length
                        listener?.invoke(length)
                    }
                    successful = supported
                } finally {
                    withInterruptCleared {
                        try {
                            targetFile.close()
                        } catch (e: IOException) {
                            if (successful) {
                                successful = false
                                throw e
                            }
                            e.printStackTrace()
                        } finally {
                            if (!successful) {
                                try {
                                    client.rm(target.remotePath)
                                } catch (e: IOException) {
                                    e.printStackTrace()
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: IOException) {
            if (e.findCauseByClass<InterruptedException>() != null) {
                throw InterruptedIOException().apply { initCause(e) }
            }
            throw ClientException(e)
        } finally {
            client.closeSafe()
        }
        if (supported) {
            LocalWatchService.onEntryCreated(target as Java8Path)
        }
        return supported
    }

    @Throws(ClientException::class)
    fun lstat(path: Path): FileAttributes {
        val client = getClient(path.authority)
        synchronized(directoryFileAttributesCache) {
            directoryFileAttributesCache[path]?.let {
                return it.also { directoryFileAttributesCache -= path }
            }
        }
        return try {
            client.lstat(path.remotePath)
        } catch (e: IOException) {
            throw ClientException(e)
        }
    }

    @Throws(ClientException::class)
    fun mkdir(path: Path, attributes: FileAttributes) {
        val client = getClient(path.authority)
        try {
            client.sftpEngine.makeDir(path.remotePath, attributes)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        LocalWatchService.onEntryCreated(path as Java8Path)
    }

    @Throws(ClientException::class)
    private fun open(path: Path, flags: Set<OpenMode>, attributes: FileAttributes): RemoteFile {
        val client = getClient(path.authority)
        return try {
            client.open(path.remotePath, flags, attributes)
        } catch (e: IOException) {
            throw ClientException(e)
        }
    }

    @Throws(ClientException::class)
    fun openByteChannel(
        path: Path,
        flags: Set<OpenMode>,
        attributes: FileAttributes,
        sync: Boolean
    ): SeekableByteChannel {
        val fileClient = getFileClient(path.authority)
        val engine = fileClient.client.sftpEngine
        val file = try {
            // Same as SFTPEngine.open(), but sent by the sender.
            val request = engine.newRequest(PacketType.OPEN)
                .putString(path.remotePath, engine.subsystem.remoteCharset)
                .putUInt32FromInt(OpenMode.toMask(flags))
                .putFileAttributes(attributes)
            val handle = fileClient.sender.request(request)
                .retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .ensurePacketTypeIs(PacketType.HANDLE)
                .readBytes()
            RemoteFile(engine, path.remotePath, handle)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        return NotifyEntryModifiedSeekableByteChannel(
            FileByteChannel(
                file, flags.contains(OpenMode.APPEND), sync, fileClient.limits, fileClient.sender
            ),
            path as Java8Path
        )
    }

    @Throws(ClientException::class)
    fun readlink(path: Path): String {
        val client = getClient(path.authority)
        return try {
            client.readlink(path.remotePath)
        } catch (e: IOException) {
            throw ClientException(e)
        }
    }

    @Throws(ClientException::class)
    fun realpath(path: Path): Path {
        val client = getClient(path.authority)
        val realPath = try {
            client.canonicalize(path.remotePath)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        return path.resolve(realPath)
    }

    @Throws(ClientException::class)
    fun remove(path: Path) {
        val attributes = lstat(path)
        val isDirectory = attributes.type == FileMode.Type.DIRECTORY
        if (isDirectory) {
            rmdir(path)
        } else {
            unlink(path)
        }
    }

    // Note that unlike POSIX rename(), this won't overwrite an existing file.
    @Throws(ClientException::class)
    fun rename(path: Path, newPath: Path) {
        if (newPath.authority != path.authority) {
            throw ClientException(
                SFTPException(Response.StatusCode.FAILURE, "Paths aren't on the same authority")
            )
        }
        val client = getClient(path.authority)
        try {
            client.rename(path.remotePath, newPath.remotePath)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        directoryFileAttributesCache -= path
        directoryFileAttributesCache -= newPath
        LocalWatchService.onEntryDeleted(path as Java8Path)
        LocalWatchService.onEntryCreated(newPath as Java8Path)
    }

    @Throws(ClientException::class)
    fun rmdir(path: Path) {
        val client = getClient(path.authority)
        try {
            client.rmdir(path.remotePath)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        directoryFileAttributesCache -= path
        LocalWatchService.onEntryDeleted(path as Java8Path)
    }

    @Throws(ClientException::class)
    fun scandir(path: Path): List<Path> {
        val client = getClient(path.authority)
        val files = try {
            client.ls(path.remotePath)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        return files.map { file ->
            // The attributes here are from lstat().
            // https://github.com/openssh/openssh-portable/blob/71241fc05db4bbb11bb29340b44b92e2575373d8/sftp-server.c#L1110
            path.resolve(file.name).also { directoryFileAttributesCache[it] = file.attributes }
        }
    }

    @Throws(ClientException::class)
    fun setstat(path: Path, attributes: FileAttributes) {
        val client = getClient(path.authority)
        try {
            client.setattr(path.remotePath, attributes)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        directoryFileAttributesCache -= path
        LocalWatchService.onEntryModified(path as Java8Path)
    }

    @Throws(ClientException::class)
    fun stat(path: Path): FileAttributes {
        val client = getClient(path.authority)
        synchronized(directoryFileAttributesCache) {
            directoryFileAttributesCache[path]?.let {
                if (it.type != FileMode.Type.SYMLINK) {
                    return it.also { directoryFileAttributesCache -= path }
                }
            }
        }
        return try {
            client.stat(path.remotePath)
        } catch (e: IOException) {
            throw ClientException(e)
        }
    }

    @Throws(ClientException::class)
    fun symlink(link: Path, target: String) {
        val client = getClient(link.authority)
        try {
            client.symlink(link.remotePath, target)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        LocalWatchService.onEntryCreated(link as Java8Path)
    }

    @Throws(ClientException::class)
    fun unlink(path: Path) {
        val client = getClient(path.authority)
        try {
            client.rm(path.remotePath)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        directoryFileAttributesCache -= path
        LocalWatchService.onEntryDeleted(path as Java8Path)
    }

    @Throws(ClientException::class)
    private fun getClient(authority: Authority): SFTPClient = getConnection(authority).client

    // File data goes through its own SFTP session where possible, so that other requests don't have
    // to wait behind the responses for everything that's in flight for open files.
    @Throws(ClientException::class)
    private fun getFileClient(authority: Authority): FileClient {
        val connection = getConnection(authority)
        synchronized(connection) {
            connection.fileClient?.let {
                if (it.client.sftpEngine.subsystem.isOpen) {
                    return it
                }
                if (it.client !== connection.client) {
                    it.client.closeSafe()
                }
                connection.fileClient = null
            }
            val client = try {
                connection.sshClient.newSFTPClient()
            } catch (e: OpenFailException) {
                // The server doesn't allow another session.
                e.printStackTrace()
                connection.client
            } catch (e: IOException) {
                throw ClientException(e)
            }
            val limits = try {
                Limits.query(client.sftpEngine)
            } catch (e: IOException) {
                e.printStackTrace()
                Limits.DEFAULT
            }
            val sender = RequestSender(client.sftpEngine) { connection.sshClient.socket.closeSafe() }
            return FileClient(client, limits, sender).also { connection.fileClient = it }
        }
    }

    @Throws(ClientException::class)
    private fun getConnection(authority: Authority): Connection {
        synchronized(connections) {
            val connection = connections[authority]
            if (connection != null) {
                if (connection.client.sftpEngine.subsystem.isOpen) {
                    return connection
                } else {
                    connection.sshClient.closeSafe()
                    connections -= authority
                }
            }
            val authentication = authenticator.getAuthentication(authority)
                ?: throw ClientException("No authentication found for $authority")
            // Without keep-alive a dead connection is only noticed once the TCP stack gives up,
            // and until then every request has to time out.
            val config = DefaultConfig().apply { keepAliveProvider = KeepAliveProvider.KEEP_ALIVE }
            val sshClient = SSHClient(config).apply { addHostKeyVerifier(PromiscuousVerifier()) }
            sshClient.connection.keepAlive.keepAliveInterval = KEEP_ALIVE_INTERVAL_SECONDS
            // The server can't send more than this per round trip, and the default of 2 MiB is
            // what limits the download speed on a fast connection with some latency.
            sshClient.connection.windowSize = WINDOW_SIZE
            try {
                sshClient.connect(authority.host, authority.port)
            } catch (e: IOException) {
                sshClient.closeSafe()
                throw ClientException(e)
            }
            try {
                sshClient.auth(authority.username, authentication.toAuthMethod())
            } catch (e: UserAuthException) {
                sshClient.closeSafe()
                throw ClientException(e)
            } catch (e: TransportException) {
                sshClient.closeSafe()
                throw ClientException(e)
            }
            val client = try {
                sshClient.newSFTPClient()
            } catch (e: IOException) {
                sshClient.closeSafe()
                throw ClientException(e)
            }
            return Connection(sshClient, client).also { connections[authority] = it }
        }
    }

    private class Connection(val sshClient: SSHClient, val client: SFTPClient) {
        var fileClient: FileClient? = null
    }

    private class FileClient(
        val client: SFTPClient,
        val limits: Limits,
        val sender: RequestSender
    )

    interface Path {
        val authority: Authority
        val remotePath: String
        fun resolve(other: String): Path
    }
}
