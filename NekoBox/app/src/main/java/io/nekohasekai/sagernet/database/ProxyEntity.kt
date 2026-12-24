package io.nekohasekai.sagernet.database

import android.content.Context
import android.content.Intent
import androidx.room.*
import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.fmt.*
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.http.toUri
import io.nekohasekai.sagernet.fmt.hysteria.*
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.fmt.mieru.MieruBean
import io.nekohasekai.sagernet.fmt.mieru.toUri
import io.nekohasekai.sagernet.fmt.naive.NaiveBean
import io.nekohasekai.sagernet.fmt.naive.buildNaiveConfig
import io.nekohasekai.sagernet.fmt.naive.toUri
import io.nekohasekai.sagernet.fmt.shadowsocks.*
import moe.matsuri.nb4a.proxy.shadowtls.ShadowTLSBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.socks.toUri
import io.nekohasekai.sagernet.fmt.ssh.SSHBean
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan_go.TrojanGoBean
import io.nekohasekai.sagernet.fmt.trojan_go.buildTrojanGoConfig
import io.nekohasekai.sagernet.fmt.trojan_go.toUri
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.tuic.toUri
import io.nekohasekai.sagernet.fmt.juicity.JuicityBean
import io.nekohasekai.sagernet.fmt.juicity.toUri
import io.nekohasekai.sagernet.fmt.masque.MASQUEBean
import io.nekohasekai.sagernet.fmt.masque.toUri
import moe.matsuri.nb4a.proxy.snell.toUri
import io.nekohasekai.sagernet.fmt.v2ray.*
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ui.profile.*
import moe.matsuri.nb4a.SingBoxOptions.MultiplexOptions
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.AnyTLSSettingsActivity
import moe.matsuri.nb4a.proxy.anytls.canExportStandardUri
import moe.matsuri.nb4a.proxy.anytls.toUri
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.config.ConfigSettingActivity
import moe.matsuri.nb4a.proxy.neko.*
import moe.matsuri.nb4a.proxy.shadowtls.ShadowTLSSettingsActivity

@Entity(
    tableName = "proxy_entities", indices = [Index("groupId", name = "groupId")]
)
data class ProxyEntity(
    @PrimaryKey(autoGenerate = true) var id: Long = 0L,
    var groupId: Long = 0L,
    var type: Int = 0,
    var userOrder: Long = 0L,
    var tx: Long = 0L,
    var rx: Long = 0L,
    var status: Int = 0,
    var ping: Int = 0,
    var uuid: String = "",
    var error: String? = null,
    var socksBean: SOCKSBean? = null,
    var httpBean: HttpBean? = null,
    var ssBean: ShadowsocksBean? = null,
    var vmessBean: VMessBean? = null,
    var trojanBean: TrojanBean? = null,
    var trojanGoBean: TrojanGoBean? = null,
    var mieruBean: MieruBean? = null,
    var naiveBean: NaiveBean? = null,
    var hysteriaBean: HysteriaBean? = null,
    var tuicBean: TuicBean? = null,
    var sshBean: SSHBean? = null,
    var wgBean: WireGuardBean? = null,
    var shadowTLSBean: ShadowTLSBean? = null,
    var anyTLSBean: AnyTLSBean? = null,
    var snellBean: moe.matsuri.nb4a.proxy.snell.SnellBean? = null,
    var juicityBean: JuicityBean? = null,
    var masqueBean: MASQUEBean? = null,
    var chainBean: ChainBean? = null,
    var nekoBean: NekoBean? = null,
    var configBean: ConfigBean? = null,
    @ColumnInfo(defaultValue = "''") var speedTestMode: String = "",
    @ColumnInfo(defaultValue = "0") var speedTestDownloadBitsPerSecond: Long = 0L,
    @ColumnInfo(defaultValue = "0") var speedTestUploadBitsPerSecond: Long = 0L,
    // 入口/出口地址与归属。IP 可被界面隐藏，服务商始终显示；归属查询失败时保持空。
    @ColumnInfo(defaultValue = "''") var entryIp: String = "",
    @ColumnInfo(defaultValue = "''") var entryProvider: String = "",
    @ColumnInfo(defaultValue = "''") var exitIp: String = "",
    @ColumnInfo(defaultValue = "''") var exitProvider: String = "",
    @ColumnInfo(defaultValue = "0") var ipInfoUpdatedAt: Long = 0L,
) : Serializable() {

    companion object {
        const val TYPE_SOCKS = 0
        const val TYPE_HTTP = 1
        const val TYPE_SS = 2
        const val TYPE_VMESS = 4
        const val TYPE_TROJAN = 6

        const val TYPE_SSH = 17
        const val TYPE_WG = 18

        const val TYPE_TROJAN_GO = 7
        const val TYPE_NAIVE = 9
        const val TYPE_HYSTERIA = 15
        const val TYPE_SHADOWTLS = 19
        const val TYPE_TUIC = 20
        const val TYPE_MIERU = 21
        const val TYPE_ANYTLS = 22
        const val TYPE_SNELL = 23
        const val TYPE_JUICITY = 24
        const val TYPE_MASQUE = 25

        const val TYPE_CONFIG = 998
        const val TYPE_NEKO = 999

        const val TYPE_CHAIN = 8

        val chainName by lazy { app.getString(R.string.proxy_chain) }

        @JvmField
        val CREATOR = object : CREATOR<ProxyEntity>() {

            override fun newInstance(): ProxyEntity {
                return ProxyEntity()
            }

            override fun newArray(size: Int): Array<ProxyEntity?> {
                return arrayOfNulls(size)
            }
        }
    }

    @Ignore
    @Transient
    var dirty: Boolean = false

    override fun initializeDefaultValues() {
    }

    override fun serializeToBuffer(output: ByteBufferOutput) {
        output.writeInt(2)

        output.writeLong(id)
        output.writeLong(groupId)
        output.writeInt(type)
        output.writeLong(userOrder)
        output.writeLong(tx)
        output.writeLong(rx)
        output.writeInt(status)
        output.writeInt(ping)
        output.writeString(uuid)
        output.writeString(error)
        output.writeString(speedTestMode)
        output.writeLong(speedTestDownloadBitsPerSecond)
        output.writeLong(speedTestUploadBitsPerSecond)
        // v2：地址归属随完整备份保存，旧备份按版本号跳过。
        output.writeString(entryIp)
        output.writeString(entryProvider)
        output.writeString(exitIp)
        output.writeString(exitProvider)
        output.writeLong(ipInfoUpdatedAt)

        val data = KryoConverters.serialize(requireBean())
        output.writeVarInt(data.size, true)
        output.writeBytes(data)

        output.writeBoolean(dirty)
    }

    /**
     * Maximum Kryo binary format version supported by this build of [ProxyEntity].
     */
    private val maxSupportedSerializationVersion: Int
        get() = 2

    override fun deserializeFromBuffer(input: ByteBufferInput) {
        readFromBuffer(input, isStrict = false)
    }

    /**
     * Strictly deserializes a [ProxyEntity] from a [ByteBufferInput] for backup import,
     * rejecting unsupported future versions, corrupted inner bean payloads, and unknown types.
     *
     * @param input Kryo input stream containing a serialized [ProxyEntity].
     * @throws IllegalArgumentException When the version, payload size, or proxy type is unsupported.
     * @throws com.esotericsoftware.kryo.KryoException When the outer or inner Kryo stream is truncated.
     */
    fun deserializeFromBufferStrict(input: ByteBufferInput) {
        readFromBuffer(input, isStrict = true)
        // Guarantee the deserialized entity carries a concrete bean before committing to Room.
        requireBean()
    }

    private fun readFromBuffer(input: ByteBufferInput, isStrict: Boolean) {
        val version = input.readInt()
        if (version < 0 || version > maxSupportedSerializationVersion) {
            throw IllegalArgumentException(
                "Unsupported ProxyEntity serialization version: $version (max supported: $maxSupportedSerializationVersion)"
            )
        }

        id = input.readLong()
        groupId = input.readLong()
        type = input.readInt()
        userOrder = input.readLong()
        tx = input.readLong()
        rx = input.readLong()
        status = input.readInt()
        ping = input.readInt()
        uuid = input.readString()
        error = input.readString()
        if (version >= 1) {
            speedTestMode = input.readString() ?: ""
            speedTestDownloadBitsPerSecond = input.readLong()
            speedTestUploadBitsPerSecond = input.readLong()
        }
        if (version >= 2) {
            entryIp = input.readString() ?: ""
            entryProvider = input.readString() ?: ""
            exitIp = input.readString() ?: ""
            exitProvider = input.readString() ?: ""
            ipInfoUpdatedAt = input.readLong()
        }
        val payloadSize = input.readVarInt(true)
        if (payloadSize < 0 || (isStrict && payloadSize == 0)) {
            throw IllegalArgumentException("Invalid ProxyEntity bean payload size: $payloadSize")
        }
        putByteArray(input.readBytes(payloadSize), isStrict = isStrict)

        dirty = input.readBoolean()
    }

    /**
     * Deserializes the protocol-specific bean payload matching [type] into this entity.
     *
     * @param byteArray Serialized Kryo bytes of the inner protocol bean.
     * @param isStrict When `true`, propagates [com.esotericsoftware.kryo.KryoException] on truncated/corrupt payloads.
     * @throws IllegalArgumentException When [type] is not recognized by this build.
     */
    @JvmOverloads
    fun putByteArray(byteArray: ByteArray, isStrict: Boolean = false) {
        fun <T : AbstractBean> decodeBean(bean: T): T =
            if (isStrict) KryoConverters.deserializeStrict(bean, byteArray)
            else KryoConverters.deserialize(bean, byteArray)

        when (type) {
            TYPE_SOCKS -> socksBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(SOCKSBean())
            TYPE_HTTP -> httpBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(HttpBean())
            TYPE_SS -> ssBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(ShadowsocksBean())
            TYPE_VMESS -> vmessBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(VMessBean())
            TYPE_TROJAN -> trojanBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(TrojanBean())
            TYPE_TROJAN_GO -> trojanGoBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(TrojanGoBean())
            TYPE_MIERU -> mieruBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(MieruBean())
            TYPE_NAIVE -> naiveBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(NaiveBean())
            TYPE_HYSTERIA -> hysteriaBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(HysteriaBean())
            TYPE_SSH -> sshBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(SSHBean())
            TYPE_WG -> wgBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(WireGuardBean())
            TYPE_TUIC -> tuicBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(TuicBean())
            TYPE_SHADOWTLS -> shadowTLSBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(ShadowTLSBean())
            TYPE_ANYTLS -> anyTLSBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(AnyTLSBean())
            TYPE_SNELL -> snellBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(moe.matsuri.nb4a.proxy.snell.SnellBean())
            TYPE_JUICITY -> juicityBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(JuicityBean())
            TYPE_MASQUE -> masqueBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(MASQUEBean())
            TYPE_CHAIN -> chainBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(ChainBean())
            TYPE_NEKO -> nekoBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(NekoBean())
            TYPE_CONFIG -> configBean = if (byteArray.isEmpty() && !isStrict) null else decodeBean(ConfigBean())
            else -> throw IllegalArgumentException("Unknown proxy entity type: $type")
        }
    }

    fun displayType(): String = when (type) {
        TYPE_SOCKS -> socksBean!!.protocolName()
        TYPE_HTTP -> if (httpBean!!.isTLS()) "HTTPS" else "HTTP"
        TYPE_SS -> "Shadowsocks"
        TYPE_VMESS -> if (vmessBean!!.isVLESS) "VLESS" else "VMess"
        TYPE_TROJAN -> "Trojan"
        TYPE_TROJAN_GO -> "Trojan-Go"
        TYPE_MIERU -> "Mieru"
        TYPE_NAIVE -> "Naïve"
        TYPE_HYSTERIA -> "Hysteria" + hysteriaBean!!.protocolVersion
        TYPE_SSH -> "SSH"
        TYPE_WG -> "WireGuard"
        TYPE_TUIC -> "TUIC"
        TYPE_SHADOWTLS -> "ShadowTLS"
        TYPE_ANYTLS -> "AnyTLS"
        TYPE_SNELL -> "Snell"
        TYPE_JUICITY -> "Juicity"
        TYPE_MASQUE -> "MASQUE"
        TYPE_CHAIN -> chainName
        TYPE_NEKO -> nekoBean!!.displayType()
        TYPE_CONFIG -> configBean!!.displayType()
        else -> "Undefined type $type"
    }

    fun displayName() = requireBean().displayName()
    fun displayAddress() = requireBean().displayAddress()

    fun requireBean(): AbstractBean {
        return when (type) {
            TYPE_SOCKS -> socksBean
            TYPE_HTTP -> httpBean
            TYPE_SS -> ssBean
            TYPE_VMESS -> vmessBean
            TYPE_TROJAN -> trojanBean
            TYPE_TROJAN_GO -> trojanGoBean
            TYPE_MIERU -> mieruBean
            TYPE_NAIVE -> naiveBean
            TYPE_HYSTERIA -> hysteriaBean
            TYPE_SSH -> sshBean
            TYPE_WG -> wgBean
            TYPE_TUIC -> tuicBean
            TYPE_SHADOWTLS -> shadowTLSBean
            TYPE_ANYTLS -> anyTLSBean
            TYPE_SNELL -> snellBean
            TYPE_JUICITY -> juicityBean
            TYPE_MASQUE -> masqueBean
            TYPE_CHAIN -> chainBean
            TYPE_NEKO -> nekoBean
            TYPE_CONFIG -> configBean
            else -> error("Undefined type $type")
        } ?: error("Null ${displayType()} profile")
    }

    fun haveLink(): Boolean {
        return when (type) {
            TYPE_CHAIN -> false
            else -> true
        }
    }

    fun haveStandardLink(): Boolean {
        return when (val bean = requireBean()) {
            is AnyTLSBean -> bean.canExportStandardUri()
            is SSHBean -> false
            is WireGuardBean -> false
            is ShadowTLSBean -> false
            is NekoBean -> false
            is ConfigBean -> false
            else -> true
        }
    }

    fun toStdLink(compact: Boolean = false): String = standardLink(requireBean())

    /** Encode a standard link from the original node or an independent export copy. */
    private fun standardLink(bean: AbstractBean): String = with(bean) {
        when (this) {
            is SOCKSBean -> toUri()
            is HttpBean -> toUri()
            is ShadowsocksBean -> toUri()
            is VMessBean -> toUriVMessVLESSTrojan(false)
            is TrojanBean -> toUriVMessVLESSTrojan(true)
            is TrojanGoBean -> toUri()
            is NaiveBean -> toUri()
            is HysteriaBean -> toUri()
            is TuicBean -> toUri()
            is AnyTLSBean -> toUri()
            is JuicityBean -> toUri()
            is MASQUEBean -> toUri()
            is moe.matsuri.nb4a.proxy.snell.SnellBean -> toUri()
            is MieruBean -> toUri()
            is NekoBean -> ""
            else -> toUniversalLink()
        }
    }

    /**
     * Encode a node share link. [privateDnsAnswer] must come from this node's configured group resolver,
     * not from display metadata. An absent or unsuitable answer leaves the original link unchanged.
     */
    fun exportLink(universal: Boolean, privateDnsAnswer: String? = null): String {
        val original = requireBean()
        val bean = original.copyForEntryAddress(privateDnsAnswer) ?: original
        return if (universal) bean.toUniversalLink() else standardLink(bean)
    }

    /** Build the same configuration for a copied root profile when a group DNS answer exists. */
    fun exportConfig(privateDnsAnswer: String? = null): Pair<String, String> {
        var name = "${requireBean().displayName()}.json"
        val profile = copy().putBean(requireBean().copyForEntryAddress(privateDnsAnswer) ?: requireBean().clone())

        return with(profile.requireBean()) {
            StringBuilder().apply {
                val config = buildConfig(profile, forExport = true)
                append(config.config)

                if (!config.externalIndex.all { it.chain.isEmpty() }) {
                    name = "profiles.txt"
                }

                for ((chain) in config.externalIndex) {
                    chain.entries.forEachIndexed { index, (port, profile) ->
                        when (val bean = profile.requireBean()) {
                            is TrojanGoBean -> {
                                append("\n\n")
                                append(bean.buildTrojanGoConfig(port))
                            }

                            is NaiveBean -> {
                                append("\n\n")
                                append(bean.buildNaiveConfig(port))
                            }

                            is HysteriaBean -> {
                                append("\n\n")
                                append(bean.buildHysteria1Config(port, null))
                            }
                        }
                    }
                }
            }.toString()
        } to name
    }

    fun needExternal(): Boolean {
        return when (type) {
            TYPE_TROJAN_GO -> true
            TYPE_NAIVE -> true
            TYPE_HYSTERIA -> !hysteriaBean!!.canUseSingBox()
            TYPE_NEKO -> true
            else -> false
        }
    }

    fun singMux(): MultiplexOptions? {
        return when (type) {
            TYPE_VMESS -> MultiplexOptions().apply {
                enabled = vmessBean!!.enableMux
                padding = vmessBean!!.muxPadding
                max_streams = vmessBean!!.muxConcurrency
                protocol = when (vmessBean!!.muxType) {
                    1 -> "smux"
                    2 -> "yamux"
                    else -> "h2mux"
                }
            }

            TYPE_TROJAN -> MultiplexOptions().apply {
                enabled = trojanBean!!.enableMux
                padding = trojanBean!!.muxPadding
                max_streams = trojanBean!!.muxConcurrency
                protocol = when (trojanBean!!.muxType) {
                    1 -> "smux"
                    2 -> "yamux"
                    else -> "h2mux"
                }
            }

            else -> null
        }
    }

    fun putBean(bean: AbstractBean): ProxyEntity {
        socksBean = null
        httpBean = null
        ssBean = null
        vmessBean = null
        trojanBean = null
        trojanGoBean = null
        mieruBean = null
        naiveBean = null
        hysteriaBean = null
        sshBean = null
        wgBean = null
        tuicBean = null
        shadowTLSBean = null
        anyTLSBean = null
        snellBean = null
        juicityBean = null
        masqueBean = null
        chainBean = null
        configBean = null
        nekoBean = null

        when (bean) {
            is SOCKSBean -> {
                type = TYPE_SOCKS
                socksBean = bean
            }

            is HttpBean -> {
                type = TYPE_HTTP
                httpBean = bean
            }

            is ShadowsocksBean -> {
                type = TYPE_SS
                ssBean = bean
            }

            is VMessBean -> {
                type = TYPE_VMESS
                vmessBean = bean
            }

            is TrojanBean -> {
                type = TYPE_TROJAN
                trojanBean = bean
            }

            is TrojanGoBean -> {
                type = TYPE_TROJAN_GO
                trojanGoBean = bean
            }

            is MieruBean -> {
                type = TYPE_MIERU
                mieruBean = bean
            }

            is NaiveBean -> {
                type = TYPE_NAIVE
                naiveBean = bean
            }

            is HysteriaBean -> {
                type = TYPE_HYSTERIA
                hysteriaBean = bean
            }

            is SSHBean -> {
                type = TYPE_SSH
                sshBean = bean
            }

            is WireGuardBean -> {
                type = TYPE_WG
                wgBean = bean
            }

            is TuicBean -> {
                type = TYPE_TUIC
                tuicBean = bean
            }

            is ShadowTLSBean -> {
                type = TYPE_SHADOWTLS
                shadowTLSBean = bean
            }

            is AnyTLSBean -> {
                type = TYPE_ANYTLS
                anyTLSBean = bean
            }

            is moe.matsuri.nb4a.proxy.snell.SnellBean -> {
                type = TYPE_SNELL
                snellBean = bean
            }

            is JuicityBean -> {
                type = TYPE_JUICITY
                juicityBean = bean
            }

            is MASQUEBean -> {
                type = TYPE_MASQUE
                masqueBean = bean
            }

            is ChainBean -> {
                type = TYPE_CHAIN
                chainBean = bean
            }

            is NekoBean -> {
                type = TYPE_NEKO
                nekoBean = bean
            }

            is ConfigBean -> {
                type = TYPE_CONFIG
                configBean = bean
            }

            else -> error("Undefined type $type")
        }
        return this
    }

    fun settingIntent(ctx: Context, isSubscription: Boolean): Intent {
        return Intent(
            ctx, when (type) {
                TYPE_SOCKS -> SocksSettingsActivity::class.java
                TYPE_HTTP -> HttpSettingsActivity::class.java
                TYPE_SS -> ShadowsocksSettingsActivity::class.java
                TYPE_VMESS -> VMessSettingsActivity::class.java
                TYPE_TROJAN -> TrojanSettingsActivity::class.java
                TYPE_TROJAN_GO -> TrojanGoSettingsActivity::class.java
                TYPE_MIERU -> MieruSettingsActivity::class.java
                TYPE_NAIVE -> NaiveSettingsActivity::class.java
                TYPE_HYSTERIA -> HysteriaSettingsActivity::class.java
                TYPE_SSH -> SSHSettingsActivity::class.java
                TYPE_WG -> WireGuardSettingsActivity::class.java
                TYPE_TUIC -> TuicSettingsActivity::class.java
                TYPE_SHADOWTLS -> ShadowTLSSettingsActivity::class.java
                TYPE_ANYTLS -> moe.matsuri.nb4a.proxy.anytls.AnyTLSSettingsActivity::class.java
                TYPE_SNELL -> moe.matsuri.nb4a.proxy.snell.SnellSettingsActivity::class.java
                TYPE_JUICITY -> JuicitySettingsActivity::class.java
                TYPE_MASQUE -> io.nekohasekai.sagernet.ui.profile.MASQUESettingsActivity::class.java
                TYPE_CHAIN -> ChainSettingsActivity::class.java
                TYPE_CONFIG -> ConfigSettingActivity::class.java
                else -> throw IllegalArgumentException()
            }
        ).apply {
            putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, id)
            putExtra(ProfileSettingsActivity.EXTRA_IS_SUBSCRIPTION, isSubscription)
        }
    }

    @androidx.room.Dao
    interface Dao {

        @Query("select * from proxy_entities")
        fun getAll(): List<ProxyEntity>

        @Query("SELECT id FROM proxy_entities WHERE groupId = :groupId ORDER BY userOrder")
        fun getIdsByGroup(groupId: Long): List<Long>

        @Query("SELECT * FROM proxy_entities WHERE groupId = :groupId ORDER BY userOrder")
        fun getByGroup(groupId: Long): List<ProxyEntity>

        @Query("SELECT * FROM proxy_entities WHERE id in (:proxyIds)")
        fun getEntities(proxyIds: List<Long>): List<ProxyEntity>

        @Query("SELECT COUNT(*) FROM proxy_entities WHERE groupId = :groupId")
        fun countByGroup(groupId: Long): Long

        @Query("SELECT  MAX(userOrder) + 1 FROM proxy_entities WHERE groupId = :groupId")
        fun nextOrder(groupId: Long): Long?

        @Query(
            """UPDATE proxy_entities SET
                speedTestMode = :mode,
                speedTestDownloadBitsPerSecond = :downloadBitsPerSecond,
                speedTestUploadBitsPerSecond = :uploadBitsPerSecond,
                ping = CASE WHEN :latencyMs > 0 THEN :latencyMs ELSE ping END,
                status = CASE WHEN :latencyMs > 0 THEN 1 WHEN status = 1 THEN 1 ELSE 0 END,
                error = CASE WHEN :latencyMs > 0 THEN NULL WHEN status = 1 THEN error ELSE NULL END
                WHERE id = :proxyId"""
        )
        fun updateSpeedTestResult(
            proxyId: Long,
            mode: String,
            downloadBitsPerSecond: Long,
            uploadBitsPerSecond: Long,
            latencyMs: Int = 0,
        ): Int

        @Query(
            """UPDATE proxy_entities SET
                speedTestMode = 'failed',
                speedTestDownloadBitsPerSecond = 0,
                speedTestUploadBitsPerSecond = 0,
                status = CASE WHEN status = 1 THEN 1 ELSE 2 END,
                error = CASE WHEN status = 1 THEN error ELSE :error END
                WHERE id = :proxyId"""
        )
        fun updateSpeedTestFailure(
            proxyId: Long,
            error: String,
        ): Int

        @Query(
            """UPDATE proxy_entities SET
                status = :status,
                ping = :ping,
                error = :error
                WHERE id = :proxyId"""
        )
        fun updateConnectivityTestResult(
            proxyId: Long,
            status: Int,
            ping: Int,
            error: String?,
        ): Int

        @Query(
            """UPDATE proxy_entities SET
                entryIp = :entryIp,
                entryProvider = :entryProvider,
                exitIp = :exitIp,
                exitProvider = :exitProvider,
                ipInfoUpdatedAt = :updatedAt
                WHERE id = :proxyId"""
        )
        fun updateIpInfo(
            proxyId: Long,
            entryIp: String,
            entryProvider: String,
            exitIp: String,
            exitProvider: String,
            updatedAt: Long,
        ): Int

        @Query("UPDATE proxy_entities SET exitIp = '', exitProvider = '' WHERE exitIp != '' OR exitProvider != ''")
        fun clearLegacyExitIpInfo(): Int

        @Query("UPDATE proxy_entities SET tx = :tx, rx = :rx WHERE id = :proxyId")
        fun updateTraffic(
            proxyId: Long,
            tx: Long,
            rx: Long,
        ): Int

        @Query("UPDATE proxy_entities SET userOrder = :userOrder WHERE id = :proxyId")
        fun updateUserOrder(
            proxyId: Long,
            userOrder: Long,
        ): Int

        @Query("UPDATE proxy_entities SET tx = 0, rx = 0 WHERE groupId = :groupId")
        fun clearTrafficByGroup(groupId: Long): Int

        @Query(
            """UPDATE proxy_entities SET
                status = 0,
                ping = 0,
                error = NULL,
                speedTestMode = '',
                speedTestDownloadBitsPerSecond = 0,
                speedTestUploadBitsPerSecond = 0
                WHERE groupId = :groupId"""
        )
        fun clearTestResults(groupId: Long): Int

        @Query("SELECT * FROM proxy_entities WHERE type = 8")
        fun getChains(): List<ProxyEntity>

        @Query("SELECT * FROM proxy_entities WHERE id = :proxyId")
        fun getById(proxyId: Long): ProxyEntity?

        @Query("SELECT id FROM proxy_entities WHERE groupId = :groupId AND id IN (:proxyIds)")
        fun getExistingIds(groupId: Long, proxyIds: List<Long>): List<Long>

        @Query("DELETE FROM proxy_entities WHERE id IN (:proxyId)")
        fun deleteById(proxyId: Long): Int

        @Query("DELETE FROM proxy_entities WHERE groupId = :groupId AND id IN (:proxyIds)")
        fun deleteByIds(groupId: Long, proxyIds: List<Long>): Int

        @Query("DELETE FROM proxy_entities WHERE groupId = :groupId")
        fun deleteByGroup(groupId: Long)

        @Query("DELETE FROM proxy_entities WHERE groupId in (:groupId)")
        fun deleteByGroup(groupId: LongArray)

        @Delete
        fun deleteProxy(proxy: ProxyEntity): Int

        @Delete
        fun deleteProxy(proxies: List<ProxyEntity>): Int

        @Update
        fun updateProxy(proxy: ProxyEntity): Int

        @Update
        fun updateProxy(proxies: List<ProxyEntity>): Int

        @Insert
        fun addProxy(proxy: ProxyEntity): Long

        @Insert
        fun insert(proxies: List<ProxyEntity>)

        @Query("DELETE FROM proxy_entities WHERE groupId = :groupId")
        fun deleteAll(groupId: Long): Int

        @Query("DELETE FROM proxy_entities")
        fun reset()

    }

    fun hasFailedSpeedTest(): Boolean =
        io.nekohasekai.sagernet.SpeedTestOutcome.isFailedSpeedTest(speedTestMode)

    fun invalidateTestResults() {
        status = 0
        ping = 0
        error = null
        speedTestMode = ""
        speedTestDownloadBitsPerSecond = 0L
        speedTestUploadBitsPerSecond = 0L
        entryIp = ""
        entryProvider = ""
        exitIp = ""
        exitProvider = ""
        ipInfoUpdatedAt = 0L
    }

    fun endpointDigest(): ByteArray = java.security.MessageDigest.getInstance("SHA-256")
        .digest(endpointFingerprint().toByteArray())

    fun endpointFingerprint(): String =
        moe.matsuri.nb4a.Protocols.Deduplication(requireBean(), displayType()).hash()

    fun subscriptionEndpointFingerprint(): String =
        moe.matsuri.nb4a.Protocols.Deduplication(requireBean(), displayType()).subscriptionHash()

    override fun describeContents(): Int {
        return 0
    }
}