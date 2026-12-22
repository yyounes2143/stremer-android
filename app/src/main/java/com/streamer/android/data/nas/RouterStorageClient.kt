package com.streamer.android.data.nas

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.protocol.commons.EnumWithValue
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Random-access readable handle for a remote video file on the router HDD.
 * Implemented by both SMB2/3 (zero-reconnect positional reads) and FTP/FTPS (high-speed REST streams).
 */
interface RouterRandomAccessFile : Closeable {
    val fileSize: Long
    val fileName: String
    val protocol: RouterProtocol

    /**
     * Reads up to [length] bytes starting at [fileOffset] into [buffer] at [offset].
     * Returns bytes read, or -1 at EOF.
     */
    @Throws(IOException::class)
    fun readAt(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int

    /**
     * Optional non-destructive small probe read (e.g. MKV Cues / MP4 moov near EOF)
     * that reads directly without resetting the sequential playback cursor.
     * Returns null if unsupported or unavailable (caller falls back to normal seek).
     */
    fun readDirectProbe(fileOffset: Long, length: Int): ByteArray? = null
}

/**
 * High-BDP LAN TCP SocketFactory tuned for Wi-Fi 5/6/7 router streaming:
 * - Enlarged 1 MB kernel receive buffer (SO_RCVBUF) so high-bitrate 4K HDR bursts stay saturated
 * - TCP_NODELAY enabled so SMB2 READ / FTP control packets experience zero Nagle delay
 */
object LanTurboSocketFactory : SocketFactory() {
    private val delegate = getDefault()

    private fun tune(socket: Socket): Socket {
        runCatching { socket.receiveBufferSize = 1024 * 1024 }
        runCatching { socket.sendBufferSize = 1024 * 1024 }
        runCatching { socket.tcpNoDelay = true }
        return socket
    }

    override fun createSocket(): Socket = tune(delegate.createSocket())
    override fun createSocket(host: String?, port: Int): Socket = tune(delegate.createSocket(host, port))
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        tune(delegate.createSocket(host, port, localHost, localPort))
    override fun createSocket(host: InetAddress?, port: Int): Socket = tune(delegate.createSocket(host, port))
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        tune(delegate.createSocket(address, port, localAddress, localPort))
}

/**
 * Natural alphanumeric comparator so `Episode 2.mkv` sorts before `Episode 10.mkv`.
 */
object NaturalNameComparator : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        val la = a.length
        val lb = b.length
        while (ia < la && ib < lb) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var na = 0L
                while (ia < la && a[ia].isDigit()) {
                    na = na * 10L + (a[ia] - '0')
                    ia++
                }
                var nb = 0L
                while (ib < lb && b[ib].isDigit()) {
                    nb = nb * 10L + (b[ib] - '0')
                    ib++
                }
                if (na != nb) return na.compareTo(nb)
            } else {
                val diff = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (diff != 0) return diff
                ia++
                ib++
            }
        }
        return (la - ia).compareTo(lb - ib)
    }
}

/**
 * Explicit FTPS (AUTH TLS) client tailored for ASUSWRT `vsftpd` with `Enable TLS support = Yes`:
 * - Trusts the router's local LAN self-signed certificate without throwing SSLHandshakeException
 * - Propagates TLS session ticket/ID from the control socket to the passive data socket when
 *   supported by Conscrypt/Android JSSE so `vsftpd` `require_ssl_reuse=YES` succeeds cleanly
 */
private class LanFtpsClient(sslContext: SSLContext) : FTPSClient(false, sslContext) {
    init {
        isEndpointCheckingEnabled = false
        hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        isRemoteVerificationEnabled = false
    }

    override fun _prepareDataSocket_(socket: Socket?) {
        super._prepareDataSocket_(socket)
        if (socket is SSLSocket) {
            runCatching {
                val controlSession: SSLSession = (this._socket_ as? SSLSocket)?.session ?: return
                val sessionContext = controlSession.sessionContext ?: return
                // Attempt Conscrypt/OpenSSL session cache lookup registration by peer host:port
                val putSession = sessionContext.javaClass.declaredMethods.firstOrNull { m ->
                    m.name == "putSession" && m.parameterCount == 1
                }
                if (putSession != null) {
                    putSession.isAccessible = true
                    putSession.invoke(sessionContext, controlSession)
                }
            }
        }
    }
}

private enum class SmbDialectProfile {
    /** Pure SMB 2.0.2..3.1.1 negotiate (no SMB1 header) — required by ASUSWRT 3.0.0.6+ */
    PURE_SMB2_3,
    /** Pure SMB 2.1 / 2.0.2 safe mode — bypasses SMB 3.1.1 preauth/crypto quirks on embedded Samba */
    SMB2_SAFE,
    /** Legacy multi-protocol negotiate fallback for older routers */
    MULTI_PROTOCOL_LEGACY
}

private enum class FtpTransportMode(val label: String) {
    FTPS_PROT_P("FTPS/TLS"),
    FTPS_PROT_C("FTPS-ClearData"),
    PLAIN_FTP("FTP")
}

/**
 * Unified high-performance SMB2/3 (smbj + BouncyCastle) and FTP/FTPS (commons-net) client
 * engineered specifically for ASUS stock firmware routers (including TUF / RT / ZenWiFi 3.0.0.6+)
 * with attached USB HDDs.
 */
class RouterStorageClient {

    private val preferredSmbProfileByHost = ConcurrentHashMap<String, SmbDialectProfile>()
    private val preferredFtpModeByHost = ConcurrentHashMap<String, FtpTransportMode>()
    private val bcSecurityProvider: BCSecurityProvider by lazy { BCSecurityProvider() }

    private val lanTrustAllSslContext: SSLContext by lazy {
        val trustAll = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        )
        SSLContext.getInstance("TLS").apply {
            init(null, trustAll, java.security.SecureRandom())
        }
    }

    private fun buildSmbConfig(profile: SmbDialectProfile, streaming: Boolean): SmbConfig {
        val builder = SmbConfig.builder()
            .withSecurityProvider(bcSecurityProvider)
            .withReadBufferSize(if (streaming) SMB_IO_BUFFER_BYTES else SMB_CONTROL_BUFFER_BYTES)
            .withWriteBufferSize(if (streaming) SMB_IO_BUFFER_BYTES else SMB_CONTROL_BUFFER_BYTES)
            .withTransactBufferSize(SMB_TRANSACT_BUFFER_BYTES)
            .withTimeout(if (streaming) 15 else 7, TimeUnit.SECONDS)
            .withSoTimeout(if (streaming) 25 else 10, TimeUnit.SECONDS)
            .withDfsEnabled(false)
            .withSigningRequired(false)

        if (streaming) {
            builder.withSocketFactory(LanTurboSocketFactory)
        }

        when (profile) {
            SmbDialectProfile.PURE_SMB2_3 -> {
                builder
                    .withMultiProtocolNegotiate(false)
                    .withDialects(
                        SMB2Dialect.SMB_3_1_1,
                        SMB2Dialect.SMB_3_0_2,
                        SMB2Dialect.SMB_3_0,
                        SMB2Dialect.SMB_2_1,
                        SMB2Dialect.SMB_2_0_2
                    )
            }
            SmbDialectProfile.SMB2_SAFE -> {
                builder
                    .withMultiProtocolNegotiate(false)
                    .withDialects(
                        SMB2Dialect.SMB_2_1,
                        SMB2Dialect.SMB_2_0_2
                    )
            }
            SmbDialectProfile.MULTI_PROTOCOL_LEGACY -> {
                builder
                    .withMultiProtocolNegotiate(true)
                    .withDialects(
                        SMB2Dialect.SMB_2_1,
                        SMB2Dialect.SMB_2_0_2
                    )
            }
        }
        return builder.build()
    }

    internal fun buildSmbWriteConfig(config: RouterStorageConfig, fallback: Boolean = false): SmbConfig {
        val profile = if (fallback) {
            SmbDialectProfile.SMB2_SAFE
        } else {
            preferredSmbProfileByHost[config.sanitizedHost] ?: SmbDialectProfile.PURE_SMB2_3
        }
        val builder = SmbConfig.builder()
            .withSecurityProvider(bcSecurityProvider)
            .withReadBufferSize(SMB_IO_BUFFER_BYTES)
            .withWriteBufferSize(SMB_WRITE_BUFFER_BYTES)
            .withTransactBufferSize(SMB_TRANSACT_BUFFER_BYTES)
            .withTimeout(30, TimeUnit.SECONDS)
            .withSoTimeout(45, TimeUnit.SECONDS)
            .withDfsEnabled(false)
            .withSigningRequired(false)
            .withSocketFactory(LanTurboSocketFactory)

        when (profile) {
            SmbDialectProfile.PURE_SMB2_3 -> {
                builder.withMultiProtocolNegotiate(false)
                    .withDialects(
                        SMB2Dialect.SMB_3_1_1,
                        SMB2Dialect.SMB_3_0_2,
                        SMB2Dialect.SMB_3_0,
                        SMB2Dialect.SMB_2_1,
                        SMB2Dialect.SMB_2_0_2
                    )
            }
            SmbDialectProfile.SMB2_SAFE -> {
                builder.withMultiProtocolNegotiate(false)
                    .withDialects(SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_2_0_2)
            }
            SmbDialectProfile.MULTI_PROTOCOL_LEGACY -> {
                builder.withMultiProtocolNegotiate(true)
                    .withDialects(SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_2_0_2)
            }
        }
        return builder.build()
    }

    internal fun <T> withSmbSessionInternal(
        config: RouterStorageConfig,
        streaming: Boolean,
        block: (Connection, Session) -> T
    ): T = withSmbSession(config, streaming, block)

    internal fun authenticateSmbSessionInternal(connection: Connection, config: RouterStorageConfig): Session =
        authenticateSmbSession(connection, config)

    internal fun openFtpWriteClientInternal(config: RouterStorageConfig): FTPClient {
        val (ftp, _) = openConfiguredFtpClient(config, forStreaming = true)
        runCatching {
            ftp.bufferSize = FTP_WRITE_BUFFER_BYTES
            ftp.setDataTimeout(Duration.ofSeconds(45))
            ftp.defaultTimeout = 30_000
            ftp.soTimeout = 45_000
        }
        return ftp
    }

    internal fun <T> withFtpWriteSessionInternal(
        config: RouterStorageConfig,
        block: (FTPClient) -> T
    ): T = withVerifiedFtpOperation(config) { ftp, _ ->
        runCatching {
            ftp.bufferSize = FTP_WRITE_BUFFER_BYTES
            ftp.setDataTimeout(Duration.ofSeconds(45))
        }
        block(ftp)
    }

    private fun orderedSmbProfilesForHost(host: String): List<SmbDialectProfile> {
        val cached = preferredSmbProfileByHost[host]
        val defaults = listOf(
            SmbDialectProfile.PURE_SMB2_3,
            SmbDialectProfile.SMB2_SAFE,
            SmbDialectProfile.MULTI_PROTOCOL_LEGACY
        )
        return if (cached != null) {
            listOf(cached) + defaults.filter { it != cached }
        } else {
            defaults
        }
    }

    private fun isSmbAuthOrShareError(err: Throwable): Boolean {
        val msg = collectErrorText(err)
        return msg.contains("STATUS_LOGON_FAILURE", ignoreCase = true) ||
            msg.contains("STATUS_ACCESS_DENIED", ignoreCase = true) ||
            msg.contains("STATUS_BAD_NETWORK_NAME", ignoreCase = true) ||
            msg.contains("STATUS_OBJECT_NAME_NOT_FOUND", ignoreCase = true) ||
            msg.contains("STATUS_OBJECT_PATH_NOT_FOUND", ignoreCase = true) ||
            msg.contains("ECONNREFUSED", ignoreCase = true) ||
            msg.contains("Connection refused", ignoreCase = true)
    }

    private fun <T> withSmbSession(
        config: RouterStorageConfig,
        streaming: Boolean,
        block: (Connection, Session) -> T
    ): T {
        val host = config.sanitizedHost
        val profiles = orderedSmbProfilesForHost(host)
        var lastError: Throwable? = null

        for (profile in profiles) {
            try {
                SMBClient(buildSmbConfig(profile, streaming)).use { client ->
                    client.connect(host, config.effectivePort).use { conn ->
                        authenticateSmbSession(conn, config).use { session ->
                            preferredSmbProfileByHost[host] = profile
                            return block(conn, session)
                        }
                    }
                }
            } catch (t: Throwable) {
                lastError = t
                if (isSmbAuthOrShareError(t)) {
                    throw t
                }
            }
        }
        throw lastError ?: IOException("Unable to connect to SMB server at $host")
    }

    private fun authenticateSmbSession(connection: Connection, config: RouterStorageConfig): Session {
        val user = config.username.trim()
        if (user.isNotBlank()) {
            return connection.authenticate(AuthenticationContext(user, config.password.toCharArray(), ""))
        }
        // ASUS Guest Access: try Guest, then Anonymous, then Linux Samba "nobody"
        return runCatching {
            connection.authenticate(AuthenticationContext.guest())
        }.recoverCatching {
            connection.authenticate(AuthenticationContext.anonymous())
        }.getOrElse {
            connection.authenticate(AuthenticationContext("nobody", CharArray(0), ""))
        }
    }

    private fun discoverSharesOnSession(session: Session, host: String): List<String> {
        val rpcShares = SmbShareEnumerator.enumerateDiskShares(session, host)
        if (rpcShares.isNotEmpty()) return rpcShares

        // Fallback: if router restricts IPC$/srvsvc for guest, gently probe common ASUS disk share names
        val found = LinkedHashSet<String>()
        for (candidate in COMMON_ASUS_SHARE_CANDIDATES) {
            runCatching {
                val s = session.connectShare(candidate)
                val isDisk = s is DiskShare
                runCatching { s.close() }
                if (isDisk) found.add(candidate)
            }
        }
        return found.toList().sortedWith(NaturalNameComparator)
    }

    /**
     * Resolves `(shareName, relativePathInsideShare)` supporting BOTH explicit Share Name mode
     * AND virtual-root mode (when `config.shareName` is left blank, the first path segment is the share!).
     */
    internal fun resolveSmbTarget(
        config: RouterStorageConfig,
        normalizedPath: String,
        shareNameOverride: String = ""
    ): Pair<String, String> {
        val explicitShare = config.sanitizedShareName
        if (explicitShare.isNotBlank()) {
            val share = shareNameOverride.ifBlank { explicitShare }
            return share to normalizedPath
        }
        // Virtual-root mode: first segment of normalizedPath is the share name
        if (normalizedPath.isEmpty()) {
            return shareNameOverride to ""
        }
        val firstSeg = normalizedPath.substringBefore('/')
        val rest = if ('/' in normalizedPath) normalizedPath.substringAfter('/') else ""
        return firstSeg to rest
    }

    private fun orderedFtpModesForHost(host: String): List<FtpTransportMode> {
        val cached = preferredFtpModeByHost[host]
        val defaults = listOf(
            FtpTransportMode.FTPS_PROT_P,
            FtpTransportMode.FTPS_PROT_C,
            FtpTransportMode.PLAIN_FTP
        )
        return if (cached != null) {
            listOf(cached) + defaults.filter { it != cached }
        } else {
            defaults
        }
    }

    private fun connectFtpWithMode(
        config: RouterStorageConfig,
        mode: FtpTransportMode,
        forStreaming: Boolean = false
    ): FTPClient {
        val ftp: FTPClient = when (mode) {
            FtpTransportMode.FTPS_PROT_P,
            FtpTransportMode.FTPS_PROT_C -> LanFtpsClient(lanTrustAllSslContext)
            FtpTransportMode.PLAIN_FTP -> FTPClient().apply {
                isRemoteVerificationEnabled = false
                if (forStreaming) {
                    setSocketFactory(LanTurboSocketFactory)
                }
            }
        }.apply {
            controlEncoding = "UTF-8"
            connectTimeout = if (forStreaming) 5_000 else 8_000
            defaultTimeout = 15_000
            setDataTimeout(Duration.ofSeconds(15))
            bufferSize = if (forStreaming) FTP_STREAM_BUFFER_BYTES else FTP_IO_BUFFER_BYTES
        }

        try {
            ftp.connect(config.sanitizedHost, config.effectivePort)
            runCatching { ftp.tcpNoDelay = true }
            if (!FTPReply.isPositiveCompletion(ftp.replyCode)) {
                throw IOException("FTP server refused connection (code ${ftp.replyCode})")
            }
            val user = config.username.trim().ifBlank { "anonymous" }
            val pass = if (config.username.trim().isBlank()) "anonymous@router" else config.password
            if (!ftp.login(user, pass)) {
                val reply = ftp.replyString?.trim().orEmpty()
                throw IOException("FTP login failed: $reply")
            }
            if (ftp is FTPSClient) {
                runCatching { ftp.execPBSZ(0) }
                val prot = if (mode == FtpTransportMode.FTPS_PROT_P) "P" else "C"
                runCatching { ftp.execPROT(prot) }
            }
            ftp.enterLocalPassiveMode()
            ftp.setFileType(FTP.BINARY_FILE_TYPE)
            if (!forStreaming) {
                runCatching { ftp.sendCommand("OPTS", "UTF8 ON") }
            }
            return ftp
        } catch (t: Throwable) {
            runCatching { ftp.disconnect() }
            throw t
        }
    }

    private fun openConfiguredFtpClient(
        config: RouterStorageConfig,
        forStreaming: Boolean = false
    ): Pair<FTPClient, FtpTransportMode> {
        val host = config.sanitizedHost
        val modes = orderedFtpModesForHost(host)
        var lastError: Throwable? = null

        for (mode in modes) {
            try {
                val ftp = connectFtpWithMode(config, mode, forStreaming = forStreaming)
                preferredFtpModeByHost[host] = mode
                return ftp to mode
            } catch (t: Throwable) {
                lastError = t
                val msg = collectErrorText(t)
                // If credentials themselves are wrong (and NOT a TLS-required 530), stop trying modes
                val isTlsRequired530 = msg.contains("encryption", ignoreCase = true) ||
                    msg.contains("TLS", ignoreCase = true) ||
                    msg.contains("SSL", ignoreCase = true)
                val isBadCreds = (msg.contains("530", ignoreCase = true) && !isTlsRequired530) ||
                    msg.contains("Login incorrect", ignoreCase = true) ||
                    msg.contains("ECONNREFUSED", ignoreCase = true) ||
                    msg.contains("Connection refused", ignoreCase = true)
                if (isBadCreds) throw t
            }
        }
        throw lastError ?: IOException("Unable to connect to FTP server at $host")
    }

    private fun <T> withVerifiedFtpOperation(
        config: RouterStorageConfig,
        block: (FTPClient, FtpTransportMode) -> T
    ): T {
        val host = config.sanitizedHost
        val modes = orderedFtpModesForHost(host)
        var lastError: Throwable? = null

        for (mode in modes) {
            var ftp: FTPClient? = null
            try {
                ftp = connectFtpWithMode(config, mode)
                val result = block(ftp, mode)
                preferredFtpModeByHost[host] = mode
                return result
            } catch (t: Throwable) {
                lastError = t
                val msg = collectErrorText(t)
                val isTlsRequired530 = msg.contains("encryption", ignoreCase = true) ||
                    msg.contains("TLS", ignoreCase = true) ||
                    msg.contains("SSL", ignoreCase = true)
                val isBadCreds = (msg.contains("530", ignoreCase = true) && !isTlsRequired530) ||
                    msg.contains("Login incorrect", ignoreCase = true) ||
                    msg.contains("ECONNREFUSED", ignoreCase = true) ||
                    msg.contains("Connection refused", ignoreCase = true)
                if (isBadCreds) throw t
            } finally {
                runCatching { ftp?.logout() }
                runCatching { ftp?.disconnect() }
            }
        }
        throw lastError ?: IOException("Unable to complete FTP operation at $host")
    }

    suspend fun discoverSmbShares(config: RouterStorageConfig): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            require(RouterPathUtils.isValidHost(config.sanitizedHost)) { "عنوان IP الراوتر غير صالح" }
            withSmbSession(config, streaming = false) { _, session ->
                discoverSharesOnSession(session, config.sanitizedHost)
            }
        }
    }

    suspend fun testConnection(config: RouterStorageConfig): RouterConnectionResult = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        if (!RouterPathUtils.isValidHost(config.sanitizedHost)) {
            return@withContext RouterConnectionResult(
                success = false,
                protocol = config.protocol,
                errorMessage = "عنوان IP الراوتر غير صالح"
            )
        }

        return@withContext when (config.protocol) {
            RouterProtocol.SMB -> testSmbConnection(config, startNs)
            RouterProtocol.FTP -> testFtpConnection(config, startNs)
        }
    }

    private fun testSmbConnection(config: RouterStorageConfig, startNs: Long): RouterConnectionResult {
        return runCatching {
            withSmbSession(config, streaming = false) { conn, session ->
                val dialect = conn.connectionContext.negotiatedProtocol.dialect.name
                val discoveredShares = discoverSharesOnSession(session, config.sanitizedHost)
                val shareToTest = config.sanitizedShareName.ifBlank { discoveredShares.firstOrNull().orEmpty() }
                var rootCount = discoveredShares.size
                if (shareToTest.isNotBlank()) {
                    (session.connectShare(shareToTest) as DiskShare).use { diskShare ->
                        val smbBase = RouterPathUtils.toSmbPath(config.sanitizedBasePath)
                        rootCount = diskShare.list(smbBase)
                            .count { it.fileName != "." && it.fileName != ".." }
                    }
                }
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                RouterConnectionResult(
                    success = true,
                    protocol = RouterProtocol.SMB,
                    latencyMs = elapsedMs,
                    discoveredShares = discoveredShares,
                    rootItemCount = rootCount,
                    serverInfo = dialect
                )
            }
        }.getOrElse { err ->
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            RouterConnectionResult(
                success = false,
                protocol = RouterProtocol.SMB,
                latencyMs = elapsedMs,
                errorMessage = formatFriendlyError(err)
            )
        }
    }

    private fun testFtpConnection(config: RouterStorageConfig, startNs: Long): RouterConnectionResult {
        return runCatching {
            withVerifiedFtpOperation(config) { ftp, mode ->
                val base = RouterPathUtils.toFtpPath(config.sanitizedBasePath)
                val files = listFtpEntries(ftp, base)
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                RouterConnectionResult(
                    success = true,
                    protocol = RouterProtocol.FTP,
                    latencyMs = elapsedMs,
                    rootItemCount = files.size,
                    serverInfo = mode.label
                )
            }
        }.getOrElse { err ->
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            RouterConnectionResult(
                success = false,
                protocol = RouterProtocol.FTP,
                latencyMs = elapsedMs,
                errorMessage = formatFriendlyError(err)
            )
        }
    }

    suspend fun listDirectory(
        config: RouterStorageConfig,
        relativePath: String
    ): Result<List<RouterFileItem>> = withContext(Dispatchers.IO) {
        runCatching {
            require(RouterPathUtils.isValidHost(config.sanitizedHost)) { "عنوان IP الراوتر غير صالح" }
            val normPath = RouterPathUtils.normalizeRelativePath(relativePath)
            val rawItems = when (config.protocol) {
                RouterProtocol.SMB -> listSmbDirectory(config, normPath)
                RouterProtocol.FTP -> listFtpDirectory(config, normPath)
            }
            rawItems.sortedWith(
                compareByDescending<RouterFileItem> { it.isDirectory }
                    .thenComparator { a, b -> NaturalNameComparator.compare(a.name, b.name) }
            )
        }
    }

    private fun listSmbDirectory(config: RouterStorageConfig, normPath: String): List<RouterFileItem> {
        val (share, relativeInsideShare) = resolveSmbTarget(config, normPath)

        return withSmbSession(config, streaming = false) { _, session ->
            // Virtual root mode: list all SMB disk shares on the router as clickable root folders!
            if (share.isBlank()) {
                val shares = discoverSharesOnSession(session, config.sanitizedHost)
                if (shares.isEmpty()) {
                    throw IOException(
                        "لم يتم العثور على مجلدات مشاركة على القرص — في صفحة الراوتر (Samba) اضغط على (+) بجانب القرص WD وتأكد من تفعيل صلاحية R/W أو جرّب بروتوكول FTP."
                    )
                }
                return@withSmbSession shares.map { shareName ->
                    RouterFileItem(
                        name = shareName,
                        fullPath = shareName,
                        isDirectory = true,
                        sizeBytes = 0L,
                        lastModifiedMs = 0L,
                        shareName = shareName
                    )
                }
            }

            (session.connectShare(share) as DiskShare).use { diskShare ->
                val smbDir = RouterPathUtils.toSmbPath(relativeInsideShare)
                diskShare.list(smbDir)
                    .asSequence()
                    .filter { info ->
                        val name = info.fileName
                        name != "." && name != ".." && !name.startsWith("._") &&
                            !name.equals("\$RECYCLE.BIN", ignoreCase = true) &&
                            !name.equals("System Volume Information", ignoreCase = true)
                    }
                    .map { info ->
                        val isDir = EnumWithValue.EnumUtils.isSet(
                            info.fileAttributes,
                            FileAttributes.FILE_ATTRIBUTE_DIRECTORY
                        )
                        RouterFileItem(
                            name = info.fileName,
                            fullPath = RouterPathUtils.joinPath(normPath, info.fileName),
                            isDirectory = isDir,
                            sizeBytes = if (isDir) 0L else info.endOfFile.coerceAtLeast(0L),
                            lastModifiedMs = runCatching { info.lastWriteTime.toEpochMillis() }.getOrDefault(0L),
                            shareName = share
                        )
                    }
                    .toList()
            }
        }
    }

    private fun listFtpDirectory(config: RouterStorageConfig, normPath: String): List<RouterFileItem> {
        return withVerifiedFtpOperation(config) { ftp, _ ->
            val ftpPath = RouterPathUtils.toFtpPath(normPath)
            val entries = listFtpEntries(ftp, ftpPath)
            entries.mapNotNull { entry ->
                val name = entry.name?.trim().orEmpty()
                if (name.isEmpty() || name == "." || name == ".." || name.startsWith("._") ||
                    name.equals("\$RECYCLE.BIN", ignoreCase = true) ||
                    name.equals("System Volume Information", ignoreCase = true)
                ) {
                    return@mapNotNull null
                }
                val isDir = entry.isDirectory || entry.isSymbolicLink
                RouterFileItem(
                    name = name,
                    fullPath = RouterPathUtils.joinPath(normPath, name),
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else entry.size.coerceAtLeast(0L),
                    lastModifiedMs = runCatching { entry.timestamp?.timeInMillis ?: 0L }.getOrDefault(0L),
                    shareName = ""
                )
            }
        }
    }

    private fun listFtpEntries(ftp: FTPClient, ftpPath: String): List<FTPFile> {
        // First try standard LIST (works best across ASUS vsftpd & FTPS); if empty, try MLSD
        val listed = ftp.listFiles(ftpPath)
        if (!FTPReply.isPositiveCompletion(ftp.replyCode) && ftp.replyCode >= 400) {
            throw IOException("FTP LIST failed (${ftp.replyCode}: ${ftp.replyString?.trim()})")
        }
        if (listed != null && listed.isNotEmpty()) {
            return listed.toList()
        }
        val mlsd = runCatching {
            val arr = ftp.mlistDir(ftpPath)
            if (arr != null && arr.isNotEmpty()) arr.toList() else null
        }.getOrNull()
        return mlsd ?: listed?.toList().orEmpty()
    }

    /**
     * Reads a small file (such as an `.srt` or `.ass` sidecar subtitle on the HDD) into RAM.
     */
    suspend fun readSmallFileBytes(
        config: RouterStorageConfig,
        relativePath: String,
        shareNameOverride: String = "",
        maxBytes: Int = 4 * 1024 * 1024
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val normPath = RouterPathUtils.normalizeRelativePath(relativePath)
            when (config.protocol) {
                RouterProtocol.SMB -> {
                    val (share, insidePath) = resolveSmbTarget(config, normPath, shareNameOverride)
                    withSmbSession(config, streaming = false) { _, session ->
                        (session.connectShare(share) as DiskShare).use { diskShare ->
                            val smbPath = RouterPathUtils.toSmbPath(insidePath)
                            diskShare.openFile(
                                smbPath,
                                EnumSet.of(AccessMask.GENERIC_READ),
                                null,
                                SMB2ShareAccess.ALL,
                                SMB2CreateDisposition.FILE_OPEN,
                                null
                            ).use { file ->
                                val size = file.fileInformation.standardInformation.endOfFile
                                    .coerceIn(0L, maxBytes.toLong()).toInt()
                                val out = ByteArrayOutputStream(size.coerceAtLeast(1024))
                                val buf = ByteArray(64 * 1024)
                                var pos = 0L
                                while (out.size() < maxBytes) {
                                    val toRead = minOf(buf.size, maxBytes - out.size())
                                    val n = file.read(buf, pos, 0, toRead)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                    pos += n
                                }
                                out.toByteArray()
                            }
                        }
                    }
                }
                RouterProtocol.FTP -> {
                    withVerifiedFtpOperation(config) { ftp, _ ->
                        val ftpPath = RouterPathUtils.toFtpPath(normPath)
                        val input = ftp.retrieveFileStream(ftpPath)
                            ?: throw IOException("FTP could not open file: $ftpPath (${ftp.replyString?.trim()})")
                        val out = ByteArrayOutputStream()
                        input.use { stream ->
                            val buf = ByteArray(32 * 1024)
                            while (out.size() < maxBytes) {
                                val toRead = minOf(buf.size, maxBytes - out.size())
                                val n = stream.read(buf, 0, toRead)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        runCatching { ftp.completePendingCommand() }
                        out.toByteArray()
                    }
                }
            }
        }
    }

    /**
     * Opens a persistent, seekable high-speed [RouterRandomAccessFile] for streaming playback.
     */
    @Throws(IOException::class)
    fun openRandomAccessFile(
        config: RouterStorageConfig,
        item: RouterFileItem
    ): RouterRandomAccessFile {
        val normPath = RouterPathUtils.normalizeRelativePath(item.fullPath)
        return when (config.protocol) {
            RouterProtocol.SMB -> {
                val (share, insidePath) = resolveSmbTarget(config, normPath, item.shareName)
                val activeProfile = preferredSmbProfileByHost[config.sanitizedHost] ?: SmbDialectProfile.PURE_SMB2_3
                SmbRandomAccessFile(
                    config = config,
                    shareName = share,
                    smbPath = RouterPathUtils.toSmbPath(insidePath),
                    fileName = item.name,
                    hintedSize = item.sizeBytes,
                    smbConfigProvider = { buildSmbConfig(activeProfile, streaming = true) },
                    fallbackSmbConfigProvider = { buildSmbConfig(SmbDialectProfile.SMB2_SAFE, streaming = true) },
                    authenticator = ::authenticateSmbSession
                )
            }
            RouterProtocol.FTP -> FtpRandomAccessFile(
                config = config,
                ftpPath = RouterPathUtils.toFtpPath(normPath),
                fileName = item.name,
                hintedSize = item.sizeBytes,
                clientOpener = { cfg -> openConfiguredFtpClient(cfg, forStreaming = true).first }
            )
        }
    }

    /**
     * Creates a remote write target on the Router HDD (SMB2/3 positional or FTP/FTPS sequential).
     * Never creates any temporary files on phone storage.
     */
    fun createWriteTarget(
        config: RouterStorageConfig,
        finalRelativePath: String,
        shareNameOverride: String = ""
    ): RouterRemoteWriteTarget {
        val normFinal = RouterPathUtils.normalizeRelativePath(finalRelativePath)
        return when (config.protocol) {
            RouterProtocol.SMB -> {
                val (share, insidePath) = resolveSmbTarget(config, normFinal, shareNameOverride)
                SmbRemoteWriteTarget(
                    client = this,
                    config = config,
                    shareName = share,
                    finalInsideSharePath = insidePath,
                    finalRelativePath = normFinal
                )
            }
            RouterProtocol.FTP -> FtpRemoteWriteTarget(
                client = this,
                config = config,
                finalRelativePath = normFinal
            )
        }
    }

    /**
     * Verifies actual write & delete permissions inside [targetFolderPath] on the router HDD,
     * and reads available free space on SMB shares when supported by the router.
     */
    suspend fun testWriteCapability(
        config: RouterStorageConfig,
        targetFolderPath: String
    ): RouterWriteTestResult = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        if (!RouterPathUtils.isValidHost(config.sanitizedHost)) {
            return@withContext RouterWriteTestResult(
                writable = false,
                message = "عنوان IP الراوتر غير صالح"
            )
        }
        val normFolder = RouterPathUtils.normalizeRelativePath(targetFolderPath)
        val probeFileName = ".streamer_write_probe_${System.currentTimeMillis()}.tmp"
        val probeRelative = RouterPathUtils.joinPath(normFolder, probeFileName)

        if (config.protocol == RouterProtocol.SMB) {
            val (share, _) = resolveSmbTarget(config, probeRelative)
            if (share.isBlank() || (config.sanitizedShareName.isBlank() && normFolder.isBlank())) {
                return@withContext RouterWriteTestResult(
                    writable = false,
                    message = "افتح أحد مجلدات القرص (مثل مجلد المشاركة) أولاً ثم اضغط تعيين كمجلد للتنزيل"
                )
            }
        }

        return@withContext runCatching {
            val target = createWriteTarget(config, probeRelative)
            target.ensureParentDirs()
            val probeBytes = "STREAMER_HDD_WRITE_OK\n".toByteArray(Charsets.UTF_8)
            target.writeSmallFileBytes(probeRelative, probeBytes)
            target.deleteRemotePath(probeRelative)

            var freeSpace: Long? = null
            var totalSpace: Long? = null
            if (config.protocol == RouterProtocol.SMB) {
                val (share, _) = resolveSmbTarget(config, probeRelative)
                if (share.isNotBlank()) {
                    runCatching {
                        withSmbSession(config, streaming = false) { _, session ->
                            (session.connectShare(share) as DiskShare).use { diskShare ->
                                val info = diskShare.shareInformation
                                freeSpace = info.callerFreeSpace.takeIf { it > 0L }
                                    ?: info.freeSpace.takeIf { it > 0L }
                                totalSpace = info.totalSpace.takeIf { it > 0L }
                            }
                        }
                    }
                }
            }
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            RouterWriteTestResult(
                writable = true,
                freeSpaceBytes = freeSpace,
                totalSpaceBytes = totalSpace,
                latencyMs = elapsedMs,
                message = "صلاحية الكتابة ممتازة والقرص جاهز للتنزيل المباشر (${elapsedMs}ms)"
            )
        }.getOrElse { err ->
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            val raw = collectErrorText(err)
            val friendly = when {
                raw.contains("STATUS_ACCESS_DENIED", ignoreCase = true) ||
                    raw.contains("550", ignoreCase = true) ||
                    raw.contains("553", ignoreCase = true) ||
                    raw.contains("Permission denied", ignoreCase = true) ->
                    "القرص للقراءة فقط — فعّل صلاحية القراءة والكتابة (R/W) لهذا المجلد في إعدادات الراوتر."
                raw.contains("STATUS_MEDIA_WRITE_PROTECTED", ignoreCase = true) ->
                    "القرص محمي ضد الكتابة على الراوتر."
                raw.contains("STATUS_DISK_FULL", ignoreCase = true) ||
                    raw.contains("552", ignoreCase = true) ->
                    "لا توجد مساحة كافية على قرص الراوتر HDD."
                else -> formatFriendlyError(err)
            }
            RouterWriteTestResult(
                writable = false,
                latencyMs = elapsedMs,
                message = friendly
            )
        }
    }

    /**
     * Writes a small file (such as an `.srt` sidecar subtitle) directly to the Router HDD.
     */
    suspend fun writeSmallRemoteFile(
        config: RouterStorageConfig,
        relativePath: String,
        bytes: ByteArray,
        shareNameOverride: String = ""
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val target = createWriteTarget(config, relativePath, shareNameOverride)
            target.ensureParentDirs()
            target.writeSmallFileBytes(RouterPathUtils.normalizeRelativePath(relativePath), bytes)
        }
    }

    /**
     * Deletes a file (completed video, `.streamerpart`, or sidecar `.srt`) from the Router HDD.
     */
    suspend fun deleteRemoteFile(
        config: RouterStorageConfig,
        relativePath: String,
        shareNameOverride: String = ""
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val norm = RouterPathUtils.normalizeRelativePath(relativePath)
            if (norm.isBlank()) return@runCatching
            val target = createWriteTarget(config, norm, shareNameOverride)
            target.deleteRemotePath(norm)
        }
    }

    companion object {
        const val SMB_IO_BUFFER_BYTES = 512 * 1024 // 512 KB sweet-spot for ASUSWRT embedded Samba (fast first-byte + full Wi-Fi saturation)
        const val MAX_SMB_READ_SLICE_PER_LOCK = 256 * 1024 // 256 KB cap per lock hold so tail probes interleave promptly
        const val SMB_WRITE_BUFFER_BYTES = 1024 * 1024 // 1 MB write window for full LAN write throughput
        const val SMB_CONTROL_BUFFER_BYTES = 128 * 1024 // 128 KB safe control/listing buffer
        const val SMB_TRANSACT_BUFFER_BYTES = 64 * 1024 // 64 KB safe for ASUSWRT embedded Samba IPC$/transact
        const val FTP_IO_BUFFER_BYTES = 512 * 1024 // 512 KB FTP control/listing buffer
        const val FTP_STREAM_BUFFER_BYTES = 256 * 1024 // 256 KB low-latency FTP streaming buffer
        const val FTP_WRITE_BUFFER_BYTES = 1024 * 1024 // 1 MB FTP upload buffer

        private val COMMON_ASUS_SHARE_CANDIDATES = listOf(
            "sda1", "sdb1", "Movies", "Videos", "Series", "Anime",
            "Downloads", "Media", "Share", "Public", "HDD", "USB"
        )

        private fun collectErrorText(err: Throwable): String {
            val parts = mutableListOf<String>()
            var cur: Throwable? = err
            var depth = 0
            while (cur != null && depth < 6) {
                val m = cur.localizedMessage ?: cur.message ?: cur.javaClass.simpleName
                if (m.isNotBlank()) parts.add("${cur.javaClass.simpleName}: $m")
                cur = cur.cause
                depth++
            }
            return parts.joinToString(" | ")
        }

        fun formatFriendlyError(err: Throwable): String {
            val raw = collectErrorText(err)
            val directMsg = err.localizedMessage?.trim().orEmpty()
            // Preserve our own Arabic domain messages directly
            if (directMsg.any { it in '\u0600'..'\u06FF' }) {
                return directMsg
            }
            return when {
                raw.contains("522", ignoreCase = true) ||
                    raw.contains("session reuse", ignoreCase = true) ||
                    raw.contains("SSLHandshake", ignoreCase = true) ->
                    "الراوتر يفرض تشفير TLS صارم على FTP — أوقف خيار (Enable TLS support = No) في صفحة FTP بالراوتر للاتصال السريع عبر الشبكة المنزلية."
                raw.contains("530", ignoreCase = true) &&
                    (raw.contains("encryption", ignoreCase = true) || raw.contains("TLS", ignoreCase = true)) ->
                    "خادم FTP يطلب تشفير TLS — جرّب إيقاف (Enable TLS support) في إعدادات FTP بالراوتر أو استخدم بروتوكول SMB."
                raw.contains("STATUS_LOGON_FAILURE", ignoreCase = true) ||
                    raw.contains("530", ignoreCase = true) ||
                    raw.contains("Login incorrect", ignoreCase = true) ->
                    "اسم المستخدم أو كلمة المرور غير صحيحة (ملاحظة: في FTP راوتر ASUS يجب إدخال اسم المستخدم وكلمة المرور لأن الدخول المجهول مغلق)."
                raw.contains("STATUS_ACCESS_DENIED", ignoreCase = true) ->
                    "تم رفض الصلاحية — تأكد من منح صلاحية القراءة (R/W) للمجلد في صفحة الراوتر أو أدخل اسم المستخدم وكلمة المرور."
                raw.contains("STATUS_BAD_NETWORK_NAME", ignoreCase = true) ->
                    "اسم المشاركة غير موجود على الراوتر — اترك حقل «اسم المشاركة» فارغاً واضغط «حفظ وتصفح» لعرض جميع المجلدات تلقائياً."
                raw.contains("ECONNREFUSED", ignoreCase = true) ||
                    raw.contains("Connection refused", ignoreCase = true) ->
                    "المنفذ مغلق على الراوتر — تأكد من تفعيل SMB أو FTP في إعدادات USB للراوتر."
                raw.contains("TimeoutException", ignoreCase = true) ||
                    raw.contains("SocketTimeoutException", ignoreCase = true) ||
                    raw.contains("Timeout expired", ignoreCase = true) ||
                    raw.contains("ETIMEDOUT", ignoreCase = true) ||
                    raw.contains("timed out", ignoreCase = true) ||
                    raw.contains("Host is unreachable", ignoreCase = true) ->
                    "انتهت مهلة الاتصال بالراوتر — تأكد أنك على نفس شبكة Wi-Fi للراوتر وأن عنوان IP صحيح (192.168.50.1)، أو جرّب التبديل بين SMB و FTP."
                else -> directMsg.ifBlank { "تعذر الاتصال بالراوتر — تحقق من بيانات الاتصال" }
            }
        }
    }
}

/**
 * Persistent SMB2/3 random-access reader with zero-reconnect positional seeks and automatic
 * recovery if the ASUS router closes an idle TCP session.
 */
private class SmbRandomAccessFile(
    private val config: RouterStorageConfig,
    private val shareName: String,
    private val smbPath: String,
    override val fileName: String,
    hintedSize: Long,
    private val smbConfigProvider: () -> SmbConfig,
    private val fallbackSmbConfigProvider: () -> SmbConfig,
    private val authenticator: (Connection, RouterStorageConfig) -> Session
) : RouterRandomAccessFile {

    override val protocol: RouterProtocol = RouterProtocol.SMB
    private val lock = Any()
    private var client: SMBClient? = null
    private var connection: Connection? = null
    private var session: Session? = null
    private var diskShare: DiskShare? = null
    private var smbFile: SmbFile? = null
    @Volatile
    private var closed = false
    @Volatile
    private var useFallbackConfig = false

    override val fileSize: Long

    init {
        openInternal()
        // If directory listing already provided exact fileSize, skip the extra synchronous SMB round-trip!
        fileSize = if (hintedSize > 0L) {
            hintedSize
        } else {
            runCatching {
                smbFile?.fileInformation?.standardInformation?.endOfFile ?: 0L
            }.getOrDefault(0L).coerceAtLeast(0L)
        }
    }

    private fun openInternal() {
        closeHandlesOnly()
        val cfgToUse = if (useFallbackConfig) fallbackSmbConfigProvider() else smbConfigProvider()
        val c = SMBClient(cfgToUse)
        try {
            val conn = c.connect(config.sanitizedHost, config.effectivePort)
            val sess = authenticator(conn, config)
            val share = sess.connectShare(shareName) as DiskShare
            val file = share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
            client = c
            connection = conn
            session = sess
            diskShare = share
            smbFile = file
        } catch (t: Throwable) {
            runCatching { c.close() }
            if (!useFallbackConfig) {
                useFallbackConfig = true
                openInternal()
                return
            }
            throw IOException("Failed to open SMB file: ${t.message}", t)
        }
    }

    override fun readAt(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed) return -1
        if (fileOffset >= fileSize) return -1
        val clampedLen = minOf(
            length.toLong(),
            fileSize - fileOffset,
            RouterStorageClient.MAX_SMB_READ_SLICE_PER_LOCK.toLong()
        ).toInt()
        if (clampedLen <= 0) return -1

        synchronized(lock) {
            if (closed) return -1
            var attempt = 0
            while (attempt < 2) {
                attempt++
                try {
                    val file = smbFile ?: run {
                        openInternal()
                        smbFile!!
                    }
                    val bytesRead = file.read(buffer, fileOffset, offset, clampedLen)
                    return if (bytesRead <= 0) -1 else bytesRead
                } catch (e: Exception) {
                    if (closed) return -1
                    if (attempt >= 2) {
                        throw IOException("SMB read error at offset $fileOffset: ${e.message}", e)
                    }
                    // Transparent auto-reconnect if router dropped idle socket
                    openInternal()
                }
            }
            return -1
        }
    }

    override fun readDirectProbe(fileOffset: Long, length: Int): ByteArray? {
        if (closed || fileOffset < 0L || fileOffset >= fileSize || length <= 0) return null
        val clampedLen = minOf(length.toLong(), fileSize - fileOffset).toInt()
        if (clampedLen <= 0) return null
        return runCatching {
            val buf = ByteArray(clampedLen)
            var filled = 0
            while (filled < clampedLen && !closed) {
                val n = readAt(fileOffset + filled, buf, filled, clampedLen - filled)
                if (n <= 0) break
                filled += n
            }
            when {
                filled <= 0 -> null
                filled == buf.size -> buf
                else -> buf.copyOf(filled)
            }
        }.getOrNull()
    }

    private fun closeHandlesOnly() {
        runCatching { smbFile?.close() }
        runCatching { diskShare?.close() }
        runCatching { session?.close() }
        runCatching { connection?.close() }
        runCatching { client?.close() }
        smbFile = null
        diskShare = null
        session = null
        connection = null
        client = null
    }

    override fun close() {
        closed = true
        synchronized(lock) {
            closeHandlesOnly()
        }
    }
}

/**
 * High-speed FTP/FTPS random-access reader with 1 MB buffered sequential reads and instant
 * clean REST <offset> reopening on out-of-window seeks (avoids ASUS vsftpd ABOR hangs).
 */
private class FtpRandomAccessFile(
    private val config: RouterStorageConfig,
    private val ftpPath: String,
    override val fileName: String,
    hintedSize: Long,
    private val clientOpener: (RouterStorageConfig) -> FTPClient
) : RouterRandomAccessFile {

    override val protocol: RouterProtocol = RouterProtocol.FTP
    private val lock = Any()
    private var ftpClient: FTPClient? = null
    private var dataStream: InputStream? = null
    private var streamPosition: Long = -1L
    @Volatile
    private var closed = false

    override val fileSize: Long

    init {
        fileSize = if (hintedSize > 0L) {
            hintedSize
        } else {
            queryFtpFileSize()
        }
    }

    private fun queryFtpFileSize(): Long {
        val ftp = clientOpener(config)
        return try {
            val sizeStr = runCatching { ftp.getSize(ftpPath) }.getOrNull()
            sizeStr?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                ?: runCatching { ftp.mlistFile(ftpPath)?.size }.getOrNull()?.takeIf { it > 0L }
                ?: runCatching { ftp.listFiles(ftpPath)?.firstOrNull()?.size }.getOrNull()?.coerceAtLeast(0L)
                ?: 0L
        } finally {
            runCatching { ftp.logout() }
            runCatching { ftp.disconnect() }
        }
    }

    private fun openStreamAt(startOffset: Long) {
        closeCurrentStream()
        val ftp = clientOpener(config)
        try {
            if (startOffset > 0L) {
                ftp.restartOffset = startOffset
            }
            val rawStream = ftp.retrieveFileStream(ftpPath)
                ?: throw IOException("FTP RETR failed (${ftp.replyString?.trim()})")
            ftpClient = ftp
            // 128 KB BufferedInputStream delivers first TCP packet immediately without holding back 512 KB
            dataStream = BufferedInputStream(rawStream, 128 * 1024)
            streamPosition = startOffset
        } catch (t: Throwable) {
            runCatching { ftp.disconnect() }
            throw IOException("FTP open error at $startOffset: ${t.message}", t)
        }
    }

    /**
     * Reads a small metadata slice (e.g. MKV Cues / MP4 moov near EOF) on a short-lived
     * independent FTP connection so the active sequential playback stream at offset 0 is
     * NOT torn down and forced to perform two extra FTPS/TLS handshakes!
     * Returns null cleanly if the router refuses a second concurrent connection.
     */
    override fun readDirectProbe(fileOffset: Long, length: Int): ByteArray? {
        if (closed || fileOffset < 0L || length <= 0) return null
        if (fileSize > 0L && fileOffset >= fileSize) return null
        val clampedLen = if (fileSize > 0L) {
            minOf(length.toLong(), fileSize - fileOffset).toInt()
        } else {
            length
        }
        if (clampedLen <= 0) return null

        var probeFtp: FTPClient? = null
        return try {
            probeFtp = clientOpener(config)
            if (fileOffset > 0L) {
                probeFtp.restartOffset = fileOffset
            }
            val raw = probeFtp.retrieveFileStream(ftpPath) ?: return null
            val out = ByteArray(clampedLen)
            var filled = 0
            raw.use { stream ->
                while (filled < clampedLen && !closed) {
                    val n = stream.read(out, filled, clampedLen - filled)
                    if (n <= 0) break
                    filled += n
                }
            }
            when {
                filled <= 0 -> null
                filled == out.size -> out
                else -> out.copyOf(filled)
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { probeFtp?.disconnect() }
        }
    }

    override fun readAt(fileOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed) return -1
        if (fileSize > 0L && fileOffset >= fileSize) return -1
        val clampedLen = if (fileSize > 0L) {
            minOf(length.toLong(), fileSize - fileOffset).toInt()
        } else {
            length
        }
        if (clampedLen <= 0) return -1

        synchronized(lock) {
            if (closed) return -1
            var attempt = 0
            while (attempt < 2) {
                attempt++
                try {
                    ensurePositioned(fileOffset)
                    val stream = dataStream ?: return -1
                    val read = stream.read(buffer, offset, clampedLen)
                    if (read > 0) {
                        streamPosition += read
                        return read
                    }
                    return -1
                } catch (e: Exception) {
                    if (closed) return -1
                    closeCurrentStream()
                    if (attempt >= 2) {
                        throw IOException("FTP read failed at $fileOffset: ${e.message}", e)
                    }
                }
            }
            return -1
        }
    }

    private fun ensurePositioned(targetOffset: Long) {
        val current = dataStream
        if (current != null && streamPosition == targetOffset) return

        // Small forward skip within 512 KB: drain existing hot TCP pipe instead of reconnecting!
        val delta = targetOffset - streamPosition
        if (current != null && streamPosition >= 0L && delta in 1L..(512L * 1024L)) {
            val discard = ByteArray(32 * 1024)
            var remaining = delta
            while (remaining > 0L) {
                val n = current.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
                if (n <= 0) break
                remaining -= n
                streamPosition += n
            }
            if (streamPosition == targetOffset) return
        }

        openStreamAt(targetOffset)
    }

    private fun closeCurrentStream() {
        runCatching { dataStream?.close() }
        runCatching { ftpClient?.disconnect() }
        dataStream = null
        ftpClient = null
        streamPosition = -1L
    }

    override fun close() {
        closed = true
        synchronized(lock) {
            closeCurrentStream()
        }
    }
}
