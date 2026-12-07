package me.zhanghai.android.files.provider.sftp.client

import me.zhanghai.android.files.util.closeSafe
import net.schmizz.concurrent.Promise
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.PacketType
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.Request
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPEngine
import net.schmizz.sshj.sftp.SFTPException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// An SFTP session that sends its requests from a thread of its own.
//
// Sending blocks while the server isn't accepting more data, and a thread that gets interrupted
// there leaves a partial request behind. The server can't make sense of anything sent after that,
// so cancelling an upload would break every other open file on the session. The thread here is
// never interrupted, and a caller that is only stops waiting for it.
class SenderEngine private constructor(private val sshClient: SSHClient) : SFTPEngine(sshClient) {
    private val executor = ThreadPoolExecutor(
        1, 1, THREAD_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue()
    ) { Thread(it, "SenderEngine").apply { isDaemon = true } }
        .apply { allowCoreThreadTimeOut(true) }

    @Volatile
    private var cachedLimits: Limits? = null

    @Throws(IOException::class)
    override fun request(request: Request): Promise<Response, SFTPException> =
        request(request, true)

    // A request that isn't cancellable is still sent if the caller is interrupted before it gets
    // its turn.
    @Throws(IOException::class)
    fun request(request: Request, isCancellable: Boolean): Promise<Response, SFTPException> {
        val future = executor.submit(Callable {
            try {
                super@SenderEngine.request(request)
            } catch (e: IOException) {
                // Sending can still fail halfway, for example when the server doesn't accept more
                // data for too long. Fail everything on this session right away.
                closeSafe()
                throw e
            }
        })
        try {
            return future.get(2 * timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            // Waiting for the server to accept more data times out by itself. This is the socket
            // not taking any, which only ends when the system gives up on the connection, and
            // until then not even the keep-alive gets to notice.
            sshClient.socket.closeSafe()
            throw IOException("Timed out sending a request", e)
        } catch (e: InterruptedException) {
            if (isCancellable) {
                // This doesn't affect a request that is already being sent.
                future.cancel(false)
            }
            Thread.currentThread().interrupt()
            throw InterruptedIOException().apply { initCause(e) }
        } catch (e: ExecutionException) {
            val cause = e.cause
            throw if (cause is IOException) cause else IOException(cause)
        }
    }

    @Throws(IOException::class)
    override fun open(path: String, modes: Set<OpenMode>, attributes: FileAttributes): File {
        // Same as SFTPEngine.open(), which doesn't give access to the handle.
        val request = newRequest(PacketType.OPEN)
            .putString(path, sub.remoteCharset)
            .putUInt32FromInt(OpenMode.toMask(modes))
            .putFileAttributes(attributes)
        val handle = request(request).retrieve(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .ensurePacketTypeIs(PacketType.HANDLE)
            .readBytes()
        return File(this, path, handle)
    }

    // Unlike supportsServerExtension(), this also works for extensions without a domain like
    // copy-data.
    fun hasServerExtension(name: String): Boolean = serverExtensions.containsKey(name)

    fun getLimits(): Limits =
        cachedLimits ?: try {
            Limits.query(this).also { cachedLimits = it }
        } catch (e: IOException) {
            e.printStackTrace()
            Limits.DEFAULT
        }

    class File(
        val engine: SenderEngine,
        path: String,
        handle: ByteArray
    ) : RemoteFile(engine, path, handle) {
        val rawHandle: ByteArray
            get() = handle

        // A request that starts with the handle.
        public override fun newRequest(type: PacketType): Request = super.newRequest(type)
    }

    companion object {
        private const val THREAD_KEEP_ALIVE_SECONDS = 30L

        @Throws(IOException::class)
        fun open(sshClient: SSHClient): SenderEngine {
            val engine = SenderEngine(sshClient)
            try {
                engine.init()
            } catch (e: IOException) {
                engine.closeSafe()
                throw e
            }
            return engine
        }
    }
}
