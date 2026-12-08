package io.nekohasekai.sagernet.fmt.mieru

import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.KryoConverters

class MieruBean : AbstractBean() {

    @JvmField var protocol: String? = null
    @JvmField var username: String? = null
    @JvmField var password: String? = null
    @JvmField var mtu: Int? = null
    @JvmField var portRange: String? = null
    @JvmField var multiplexing: String? = null
    @JvmField var handshakeMode: String? = null
    @JvmField var trafficPattern: String? = null

    override fun canTCPing(): Boolean = !protocol.equals("UDP", ignoreCase = true)

    override fun initializeDefaultValues() {
        if ((serverPort ?: 0) !in 1..65535 && !portRange.isNullOrBlank()) {
            serverPort = portRange!!.substringBefore('-').substringBefore(':').trim()
                .toIntOrNull()?.takeIf { it in 1..65535 } ?: 1080
        }
        super.initializeDefaultValues()
        if ((serverPort ?: 0) !in 1..65535) serverPort = 1080
        if (protocol == null) protocol = "TCP"
        if (username == null) username = ""
        if (password == null) password = ""
        if (mtu == null) mtu = 1400
        if (portRange == null) portRange = ""
        if (multiplexing == null) multiplexing = ""
        if (handshakeMode == null) handshakeMode = ""
        if (trafficPattern == null) trafficPattern = ""
    }

    override fun serialize(output: ByteBufferOutput) {
        output.writeInt(2)
        super.serialize(output)
        output.writeString(protocol)
        output.writeString(username)
        output.writeString(password)
        if (protocol == "UDP") output.writeInt(mtu ?: 1400)
        output.writeString(portRange)
        output.writeString(multiplexing)
        output.writeString(handshakeMode)
        output.writeString(trafficPattern)
    }

    override fun deserialize(input: ByteBufferInput) {
        val version = input.readInt()
        super.deserialize(input)
        protocol = input.readString()
        username = input.readString()
        password = input.readString()
        if (protocol == "UDP") mtu = input.readInt()
        if (version >= 1) {
            portRange = input.readString()
            multiplexing = input.readString()
            handshakeMode = input.readString()
        }
        if (version >= 2) trafficPattern = input.readString()
    }

    override fun clone(): MieruBean =
        KryoConverters.deserialize(MieruBean(), KryoConverters.serialize(this))

    companion object {
        @JvmField val CREATOR = object : CREATOR<MieruBean>() {
            override fun newInstance() = MieruBean()
            override fun newArray(size: Int) = arrayOfNulls<MieruBean>(size)
        }
    }
}
