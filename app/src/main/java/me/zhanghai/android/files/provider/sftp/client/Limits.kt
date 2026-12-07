package me.zhanghai.android.files.provider.sftp.client

import net.schmizz.sshj.sftp.PacketType
import net.schmizz.sshj.sftp.SFTPEngine
import java.io.IOException
import java.util.concurrent.TimeUnit

// Largest data length for a single read or write request.
class Limits(val readLength: Int, val writeLength: Int) {
    companion object {
        // Every server is required to support at least this much.
        private const val DEFAULT_LENGTH = 32 * 1024

        // Same cap as the OpenSSH client.
        private const val MAX_LENGTH = 255 * 1024

        val DEFAULT = Limits(DEFAULT_LENGTH, DEFAULT_LENGTH)

        // @see https://github.com/openssh/openssh-portable/blob/master/PROTOCOL
        @Throws(IOException::class)
        fun query(engine: SFTPEngine): Limits {
            if (!engine.supportsServerExtension("limits", "openssh.com")) {
                return DEFAULT
            }
            val response = engine.request(engine.newExtendedRequest("limits@openssh.com"))
                .retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            response.ensurePacketTypeIs(PacketType.EXTENDED_REPLY)
            // max-packet-length
            response.readUInt64()
            val readLength = response.readUInt64()
            val writeLength = response.readUInt64()
            return Limits(readLength.toLength(), writeLength.toLength())
        }

        // 0 means the server didn't specify a limit.
        private fun Long.toLength(): Int =
            if (this in DEFAULT_LENGTH..MAX_LENGTH) toInt()
            else if (this in 0 until DEFAULT_LENGTH) DEFAULT_LENGTH
            else MAX_LENGTH
    }
}
