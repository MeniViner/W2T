package w2t.account

import com.drdisagree.teledrive.core.telegram.TelegramProxy
import com.drdisagree.teledrive.core.telegram.TelegramProxyType
import com.drdisagree.teledrive.domain.model.ProxyServer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

internal class LoginRoutes(val servers: List<ProxyServer> = emptyList(), val enabled: Boolean = false) {
    init {
        require(servers.size <= 64 && servers.distinctBy { it.id }.size == servers.size)
        require(!enabled || servers.isNotEmpty())
        require(servers.isEmpty() || servers.count { it.isActive } == 1)
        servers.forEach {
            require(it.host.isNotBlank() && it.host.length <= 255 && it.port in 1..65535)
            require(it.host.none { c -> c.isWhitespace() || c.isISOControl() || c in "/?#@" })
            require(it.type != TelegramProxyType.MTPROTO || !it.secret.isNullOrBlank())
            require(listOfNotNull(it.username, it.password, it.secret, it.label).all { text -> text.length <= 2048 })
        }
    }

    fun selected(): TelegramProxy? {
        if (!enabled) return null
        val server = servers.single { it.isActive }
        return TelegramProxy(server.type, server.host, server.port, server.username, server.password, server.secret)
    }

    fun bytes(): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { data ->
            data.writeUTF("w2t-proxy-v1")
            data.writeBoolean(enabled)
            data.writeInt(servers.size)
            servers.forEach {
                data.writeUTF(it.id)
                data.writeUTF(it.label)
                data.writeUTF(it.type.name)
                data.writeUTF(it.host)
                data.writeInt(it.port)
                data.writeUTF(it.username.orEmpty())
                data.writeUTF(it.password.orEmpty())
                data.writeUTF(it.secret.orEmpty())
                data.writeBoolean(it.isActive)
            }
        }
        return buffer.toByteArray()
    }

    companion object {
        fun decode(bytes: ByteArray): LoginRoutes = DataInputStream(ByteArrayInputStream(bytes)).use { data ->
            check(data.readUTF() == "w2t-proxy-v1")
            val enabled = data.readBoolean()
            val count = data.readInt()
            require(count in 0..64)
            val records = List(count) {
                ProxyServer(data.readUTF(), data.readUTF(), TelegramProxyType.valueOf(data.readUTF()),
                    data.readUTF(), data.readInt(), data.readUTF().ifEmpty { null },
                    data.readUTF().ifEmpty { null }, data.readUTF().ifEmpty { null }, data.readBoolean())
            }
            require(data.read() == -1)
            LoginRoutes(records, enabled)
        }
    }
}
