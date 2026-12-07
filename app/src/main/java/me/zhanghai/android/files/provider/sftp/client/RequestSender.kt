package me.zhanghai.android.files.provider.sftp.client

import me.zhanghai.android.files.util.closeSafe
import net.schmizz.concurrent.Promise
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

// Sends the requests of an SFTP session from a thread of its own.
//
// Sending blocks while the server isn't accepting more data, and a thread that gets interrupted
// there leaves a partial request behind. The server can't make sense of anything sent after that,
// so cancelling an upload would break every other open file on the session. The thread here is
// never interrupted, and a caller that is only stops waiting for it.
class RequestSender(
    private val engine: SFTPEngine,
    // Closes the socket of the connection.
    private val abort: () -> Unit
) {
    private val executor = ThreadPoolExecutor(
        1, 1, THREAD_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue()
    ) { Thread(it, "RequestSender").apply { isDaemon = true } }
        .apply { allowCoreThreadTimeOut(true) }

    // A request that isn't cancellable is still sent if the caller is interrupted before it gets
    // its turn.
    @Throws(IOException::class)
    fun request(
        request: Request,
        isCancellable: Boolean = true
    ): Promise<Response, SFTPException> {
        val future = executor.submit(Callable {
            try {
                engine.request(request)
            } catch (e: IOException) {
                // Sending can still fail halfway, for example when the server doesn't accept more
                // data for too long. Fail everything on this session right away.
                engine.closeSafe()
                throw e
            }
        })
        try {
            return future.get(2 * engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            // Waiting for the server to accept more data times out by itself. This is the socket
            // not taking any, which only ends when the system gives up on the connection, and
            // until then not even the keep-alive gets to notice.
            abort()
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

    companion object {
        private const val THREAD_KEEP_ALIVE_SECONDS = 30L
    }
}
