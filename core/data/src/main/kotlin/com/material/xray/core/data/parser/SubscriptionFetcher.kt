package com.material.xray.core.data.parser

import com.material.xray.core.common.platform.PlatformInfo
import com.material.xray.core.common.platform.deviceModel
import com.material.xray.core.model.HAPP_USER_AGENT
import com.material.xray.core.model.NON_PROXY_OUTBOUND_PROTOCOLS
import com.material.xray.core.model.Protocol
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_CONGESTION
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_DOWN
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_INSECURE
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_OBFS
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_OBFS_PACKET_SIZE
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_OBFS_PASSWORD
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_PIN_SHA256
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_UDP_HOP_INTERVAL
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_UDP_HOP_PORTS
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_UDP_IDLE_TIMEOUT
import com.material.xray.core.model.SERVER_EXTRA_HYSTERIA_UP
import com.material.xray.core.model.SERVER_EXTRA_PROXY_OUTBOUND_COUNT
import com.material.xray.core.model.SERVER_EXTRA_USERNAME
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_ADDRESS
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_ALLOWED_IPS
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_KEEP_ALIVE
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_MTU
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_PRESHARED_KEY
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_PUBLIC_KEY
import com.material.xray.core.model.SERVER_EXTRA_WIREGUARD_RESERVED
import com.material.xray.core.model.ServerConfig
import com.material.xray.core.model.SubscriptionAppRouting
import com.material.xray.core.model.SubscriptionMetadata
import com.material.xray.core.model.SubscriptionRequestIdentity
import com.material.xray.core.model.SubscriptionRouting
import com.material.xray.core.model.SubscriptionUserAgentMode
import com.material.xray.core.model.parseCertificateFingerprints
import com.material.xray.core.network.AppHttpClient
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.koin.core.annotation.Singleton

data class FetchedSubscription(
    val configs: List<ServerConfig>,
    val metadata: SubscriptionMetadata = SubscriptionMetadata(),
    val resolvedUrl: String,
    val permanentRedirectUrl: String? = null,
    val appRouting: SubscriptionAppRouting? = null,
    val routing: SubscriptionRouting? = null,
)

// Real subscriptions with thousands of nodes stay in the low megabytes.
const val MAX_SUBSCRIPTION_BODY_BYTES = 16L * 1024 * 1024

class SubscriptionFetchException(
    val reason: Reason,
    val statusCode: Int? = null,
) : IOException(
    when (reason) {
        Reason.INVALID_URL -> "Invalid subscription URL"
        Reason.HTTP_STATUS -> "Subscription request failed with HTTP $statusCode"
        Reason.INSECURE_TRANSPORT -> "Subscription must be fetched over HTTPS"
        Reason.EMPTY_RESPONSE -> "Subscription returned an empty response with HTTP $statusCode"
        Reason.UNSUPPORTED_CONTENT -> "Subscription did not contain any supported configurations"
        Reason.RESPONSE_TOO_LARGE -> "Subscription response exceeds $MAX_SUBSCRIPTION_BODY_BYTES bytes"
    },
) {
    enum class Reason {
        INVALID_URL,
        HTTP_STATUS,
        INSECURE_TRANSPORT,
        EMPTY_RESPONSE,
        UNSUPPORTED_CONTENT,
        RESPONSE_TOO_LARGE,
    }
}

class SubscriptionHardwareIdRequiredException : IOException("Subscription requires hardware ID consent")

@Singleton
class SubscriptionFetcher(
    private val httpClient: AppHttpClient,
    private val deviceIdentity: SubscriptionDeviceIdentity,
    private val platformInfo: PlatformInfo,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val parser = ShareLinkParser()
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    suspend fun fetch(
        url: String,
        preferJson: Boolean = false,
        allowInsecureUpdates: Boolean = false,
    ): List<ServerConfig> = fetchWithMetadata(
        url = url,
        preferJson = preferJson,
        allowInsecureUpdates = allowInsecureUpdates,
    ).configs

    /**
     * Re-derives a [ServerConfig] from a single edited JSON config document, so a locally edited
     * raw config updates its protocol, address, port, transport and security instead of keeping the
     * values the provider originally shipped. Null when [body] is not a usable JSON config.
     */
    fun parseJsonConfig(body: String): ServerConfig? = parseJsonSubscription(body).firstOrNull()

    /**
     * @param protectJsonProfiles whether the subscription holds JSON profiles, which a share link
     * list must not replace. When /json cannot be reached, or answers with a server error or a
     * rate limit, the saved URL is fetched instead; with this set, its result only counts if it
     * holds JSON profiles too, and the fetch fails with the /json error otherwise.
     */
    suspend fun fetchWithMetadata(
        url: String,
        identity: SubscriptionRequestIdentity = SubscriptionRequestIdentity(),
        preferJson: Boolean = false,
        allowInsecureUpdates: Boolean = false,
        requireHardwareIdConsent: Boolean = false,
        protectJsonProfiles: Boolean = true,
    ): FetchedSubscription {
        val normalizedUrl = url.trim()
        val httpUrl = normalizedUrl.toHttpUrlOrNull()
            ?: throw SubscriptionFetchException(SubscriptionFetchException.Reason.INVALID_URL)
        if (!allowInsecureUpdates && !httpUrl.isHttps) {
            throw SubscriptionFetchException(SubscriptionFetchException.Reason.INSECURE_TRANSPORT)
        }
        return httpClient.use { baseClient ->
            withContext(ioDispatcher) {
                // Strict requests carry the subscription token plus identity headers, so no hop may leave
                // the device in cleartext. OkHttp follows redirects internally, so enforce that boundary at
                // the client level. The per-subscription opt-in deliberately relaxes both transport checks.
                val client = baseClient.subscriptionClient(allowInsecureUpdates)
                fetchWithMetadata(client, httpUrl, normalizedUrl, identity, preferJson, allowInsecureUpdates, requireHardwareIdConsent, protectJsonProfiles)
            }
        }
    }

    private fun fetchWithMetadata(
        client: OkHttpClient,
        httpUrl: HttpUrl,
        normalizedUrl: String,
        identity: SubscriptionRequestIdentity,
        preferJson: Boolean,
        allowInsecureUpdates: Boolean,
        requireHardwareIdConsent: Boolean,
        protectJsonProfiles: Boolean,
    ): FetchedSubscription {
        var jsonFailure: Exception? = null
        if (preferJson) {
            httpUrl.jsonEndpointOrNull()?.let { jsonUrl ->
                val jsonSubscription = try {
                    fetchUrl(
                        client,
                        jsonUrl,
                        identity,
                        originalUrl = jsonUrl.toString(),
                        allowInsecureUpdates = allowInsecureUpdates,
                        requireHardwareIdConsent = requireHardwareIdConsent,
                    )
                } catch (error: Exception) {
                    if (error.endsFetch()) throw error
                    if (!error.meansNoJsonEndpoint()) jsonFailure = error
                    null
                }
                if (jsonSubscription != null && jsonSubscription.configs.isNotEmpty()) {
                    return jsonSubscription.copy(permanentRedirectUrl = null)
                }
            }
        }

        val fetched = fetchUrl(
            client,
            httpUrl,
            identity,
            originalUrl = normalizedUrl,
            allowInsecureUpdates = allowInsecureUpdates,
            requireHardwareIdConsent = requireHardwareIdConsent,
        )
        // A flaky /json must fail the refresh rather than swap JSON profiles for the saved URL's share
        // links: that list may carry fewer servers, and losing the selected one used to cost the user
        // their connection. A panel may also answer with a server error for a path it does not serve,
        // so the saved URL still counts when nothing is lost by using it.
        jsonFailure?.let { if (protectJsonProfiles && fetched.configs.none { config -> config.rawConfigJson.isNotBlank() }) throw it }
        return fetched
    }

    private fun fetchUrl(
        client: OkHttpClient,
        httpUrl: HttpUrl,
        identity: SubscriptionRequestIdentity,
        originalUrl: String,
        allowInsecureUpdates: Boolean,
        requireHardwareIdConsent: Boolean,
    ): FetchedSubscription {
        val request = SubscriptionStandardHeaders.applyRequestHeaders(
            builder = Request.Builder()
                .url(httpUrl),
            values = buildHeaderValues(identity),
        ).build()

        return client.newCall(request).execute().use { response ->
            identity.checkHardwareIdConsent(parseMetadata(response.headers).requiresHardwareId, requireHardwareIdConsent)
            if (requireHardwareIdConsent && !identity.sendHardwareId && !response.isSuccessful) {
                val headers = SubscriptionBodyComments.merge(response.headers, bodyCommentHeaders(response.readCappedBody().orEmpty()))
                identity.checkHardwareIdConsent(parseMetadata(headers).requiresHardwareId, requireHardwareIdConsent)
            }
            response.requireValidSubscriptionResponse(allowInsecureUpdates)

            val resolvedUrl = response.request.url.toString()
            val bodyText = response.readSubscriptionBody()

            val headers = SubscriptionBodyComments.merge(
                responseHeaders = response.headers,
                bodyHeaders = bodyCommentHeaders(bodyText),
            )
            val metadata = parseMetadata(headers)
            identity.checkHardwareIdConsent(metadata.requiresHardwareId, requireHardwareIdConsent)
            val useProfileDns = parseUseProfileDnsHeader(headers)
            val coreRequirement = parseCoreRequirementHeaders(headers)
            val providerGeoData = SubscriptionRoutingHeaderParser.parseGeoData(headers)
            val configs = parseSubscriptionBody(
                body = bodyText,
                contentType = metadata.contentType,
            ).map { config ->
                config.copy(
                    subscriptionUseProfileDns = useProfileDns,
                    subscriptionCoreRequirement = coreRequirement,
                    subscriptionGeoData = providerGeoData?.takeIf { config.rawConfigJson.isNotBlank() },
                )
            }

            if (configs.isEmpty()) {
                throw SubscriptionFetchException(
                    reason = SubscriptionFetchException.Reason.UNSUPPORTED_CONTENT,
                    statusCode = response.code,
                )
            }

            FetchedSubscription(
                configs = configs,
                metadata = metadata,
                resolvedUrl = resolvedUrl,
                permanentRedirectUrl = response.permanentRedirectTarget(originalUrl = originalUrl),
                appRouting = parseAppRouting(headers),
                routing = parseRouting(headers),
            )
        }
    }

    private fun SubscriptionRequestIdentity.checkHardwareIdConsent(required: Boolean, checkConsent: Boolean) {
        if (checkConsent && !sendHardwareId && required) throw SubscriptionHardwareIdRequiredException()
    }

    // Panels that cannot set response headers embed the same metadata as `#key: value` comment
    // lines in the body. Bodies are usually base64-encoded wholesale, so fall back to the decoded
    // text when the raw body carries no known comment headers.
    private fun bodyCommentHeaders(bodyText: String): Headers {
        SubscriptionBodyComments.parse(bodyText)
            .takeIf { it.size > 0 }
            ?.let { return it }
        val decoded = decodeBase64ToUtf8(bodyText) ?: return Headers.headersOf()
        return SubscriptionBodyComments.parse(decoded)
    }

    private fun Response.requireValidSubscriptionResponse(allowInsecureUpdates: Boolean) {
        val errorReason = when {
            !allowInsecureUpdates && !request.url.isHttps -> SubscriptionFetchException.Reason.INSECURE_TRANSPORT
            !allowInsecureUpdates && redirectsToCleartext() -> SubscriptionFetchException.Reason.INSECURE_TRANSPORT
            !isSuccessful -> SubscriptionFetchException.Reason.HTTP_STATUS
            else -> null
        }
        if (errorReason != null) {
            throw SubscriptionFetchException(reason = errorReason, statusCode = code)
        }
    }

    // followSslRedirects(false) stops OkHttp from following an HTTPS -> HTTP redirect, so such a
    // response surfaces here as an unfollowed 3xx. Reporting it as insecure transport rather than a
    // plain HTTP status keeps the error actionable.
    private fun Response.redirectsToCleartext(): Boolean {
        if (!isRedirect) return false
        val location = header("Location") ?: return false
        return request.url.resolve(location)?.isHttps == false
    }

    private fun OkHttpClient.subscriptionClient(allowInsecureUpdates: Boolean): OkHttpClient {
        val builder = newBuilder()
            .followSslRedirects(allowInsecureUpdates)
        if (allowInsecureUpdates) {
            val trustManager = InsecureSubscriptionTrustManager
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(trustManager), SecureRandom())
            }
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
                // Self-signed panel certificates rarely match the host, and are often reached by IP.
                .hostnameVerifier { _, _ -> true }
        }
        return builder.build()
    }

    private fun Response.readSubscriptionBody(): String {
        val bodyText = readCappedBody() ?: throw SubscriptionFetchException(
            reason = SubscriptionFetchException.Reason.RESPONSE_TOO_LARGE,
            statusCode = code,
        )
        if (bodyText.isBlank()) {
            throw SubscriptionFetchException(
                reason = SubscriptionFetchException.Reason.EMPTY_RESPONSE,
                statusCode = code,
            )
        }
        return bodyText
    }

    // Reading an unbounded body into a String, and then base64-decoding it, ran low-memory devices
    // out of heap. string() continues from the bytes request() has already buffered, so it still
    // handles the charset and BOM. Returns null when the body is over the cap.
    private fun Response.readCappedBody(): String? {
        if (body.contentLength() > MAX_SUBSCRIPTION_BODY_BYTES) return null
        if (body.source().request(MAX_SUBSCRIPTION_BODY_BYTES + 1)) return null
        return body.string()
    }

    /** Cancellation and missing hardware ID consent say nothing about /json, and no other URL may be tried. */
    private fun Exception.endsFetch(): Boolean = this is CancellationException || this is SubscriptionHardwareIdRequiredException

    /**
     * True when /json answered with something that is not a JSON subscription, so the provider has
     * no such endpoint. Transport errors, server errors and rate limits say nothing about that.
     */
    private fun Exception.meansNoJsonEndpoint(): Boolean = when {
        this is SubscriptionFetchException && reason == SubscriptionFetchException.Reason.HTTP_STATUS -> {
            val code = statusCode ?: 0
            code in 400..499 && code != HTTP_REQUEST_TIMEOUT && code != HTTP_TOO_MANY_REQUESTS
        }

        this is SubscriptionFetchException -> true

        this is IOException -> false

        else -> true
    }

    private fun HttpUrl.jsonEndpointOrNull(): HttpUrl? {
        if (pathSegments.lastOrNull().equals("json", ignoreCase = true)) return null
        return newBuilder().addPathSegment("json").build()
    }

    private fun parseSubscriptionBody(body: String, contentType: String?): List<ServerConfig> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyList()

        return when {
            isJsonContentType(contentType) -> {
                parseJsonSubscription(trimmed).ifEmpty { parseLegacySubscription(trimmed) }
            }

            isPlainTextContentType(contentType) -> parseLegacySubscription(trimmed)

            else -> parseBestEffortSubscription(trimmed)
        }
    }

    private fun parseBestEffortSubscription(body: String): List<ServerConfig> {
        parseJsonSubscription(body).takeIf { it.isNotEmpty() }?.let { return it }
        parseLegacySubscription(body).takeIf { it.isNotEmpty() }?.let { return it }

        val decoded = decodeBase64ToUtf8(body) ?: return emptyList()
        parseJsonSubscription(decoded).takeIf { it.isNotEmpty() }?.let { return it }
        return parser.parseMultiple(decoded)
    }

    private fun parseLegacySubscription(body: String): List<ServerConfig> {
        val direct = parser.parseMultiple(body)
        val decoded = decodeBase64ToUtf8(body)
        val decodedConfigs = decoded?.let(parser::parseMultiple).orEmpty()
        return if (decodedConfigs.size > direct.size) decodedConfigs else direct
    }

    private fun parseJsonSubscription(body: String): List<ServerConfig> = runCatching {
        val items = when (val root = json.parseToJsonElement(body)) {
            is JsonArray -> root
            is JsonObject -> JsonArray(listOf(root))
            else -> JsonArray(emptyList())
        }

        items.mapIndexedNotNull { index, item ->
            runCatching { (item as? JsonObject)?.toServerConfig(index) }.getOrNull()
        }
    }.getOrDefault(emptyList())

    private fun JsonObject.toServerConfig(index: Int): ServerConfig {
        val canonicalJson = json.encodeToString(JsonObject.serializer(), this)
        val remarks = findString("remarks")
            ?: findString("remark")
            ?: findString("name")

        val proxyOutbounds = findArray("outbounds")
            ?.mapNotNull { it as? JsonObject }
            ?.filter { outbound ->
                outbound.findString("protocol")
                    ?.lowercase()
                    ?.let { it !in NON_PROXY_OUTBOUND_PROTOCOLS }
                    ?: true
            }
            .orEmpty()
        val proxyOutbound = proxyOutbounds.firstOrNull { outbound ->
            outbound.findString("tag").equals("proxy", ignoreCase = true)
        } ?: proxyOutbounds.firstOrNull()

        val derived = proxyOutbound?.let(::deriveOutbound)
            ?: DerivedOutbound(
                protocol = Protocol.RAW,
                address = findFirstStringRecursive("address").orEmpty(),
                port = findFirstIntRecursive("port") ?: 0,
                password = findFirstStringRecursive("id")
                    ?: findFirstStringRecursive("password").orEmpty(),
                extra = emptyMap(),
            )

        val streamSettings = proxyOutbound?.findObject("streamSettings")
        val securityType = streamSettings?.findString("security")?.ifBlank { null } ?: "none"

        val transport = ServerConfig.Transport(
            type = streamSettings?.findString("network")?.ifBlank { null } ?: "tcp",
            path = parseTransportPath(streamSettings).orEmpty(),
            host = parseTransportHost(streamSettings).orEmpty(),
            serviceName = streamSettings
                ?.findObject("grpcSettings")
                ?.findString("serviceName")
                .orEmpty(),
            mode = streamSettings
                ?.findObject("xhttpSettings")
                ?.findString("mode")
                .orEmpty(),
        )

        val security = ServerConfig.Security(
            type = securityType,
            sni = parseSecurityServerName(streamSettings).orEmpty(),
            fingerprint = parseSecurityFingerprint(streamSettings).orEmpty(),
            pinnedPeerCertSha256 = streamSettings?.findObject("tlsSettings")?.findString("pinnedPeerCertSha256")
                ?.let(::parseCertificateFingerprints).orEmpty(),
            alpn = parseSecurityAlpn(streamSettings),
            publicKey = streamSettings
                ?.findObject("realitySettings")
                ?.findString("publicKey")
                .orEmpty(),
            shortId = streamSettings
                ?.findObject("realitySettings")
                ?.findString("shortId")
                .orEmpty(),
        )

        val resolvedName = remarks
            ?.takeIf { !it.equals("null", ignoreCase = true) && it.isNotBlank() }
            ?: proxyOutbound?.findString("tag")?.takeIf { it.isNotBlank() }
            ?: derived.address.takeIf { it.isNotBlank() }?.let { address ->
                if (derived.port > 0) "$address:${derived.port}" else address
            }
            ?: "JSON Config ${index + 1}"

        return ServerConfig(
            protocol = derived.protocol,
            name = resolvedName,
            address = derived.address,
            port = derived.port,
            password = derived.password,
            transport = transport,
            security = security,
            extra = derived.extra + (SERVER_EXTRA_PROXY_OUTBOUND_COUNT to proxyOutbounds.size.toString()),
            rawConfigJson = canonicalJson,
        )
    }

    private fun deriveOutbound(outbound: JsonObject): DerivedOutbound {
        val protocolName = outbound.findString("protocol")?.lowercase().orEmpty()
        val settings = outbound.findObject("settings")

        return when (protocolName) {
            "vless" -> deriveVlessOutbound(outbound, settings)
            "vmess" -> deriveVmessOutbound(outbound, settings)
            "trojan" -> deriveServerOutbound(outbound, settings, Protocol.TROJAN, passwordKey = "password")
            "shadowsocks", "ss" -> deriveShadowsocksOutbound(outbound, settings)
            "hysteria" -> deriveHysteriaOutbound(outbound, settings)
            "http" -> deriveAuthenticatedProxyOutbound(outbound, settings, Protocol.HTTP)
            "socks" -> deriveAuthenticatedProxyOutbound(outbound, settings, Protocol.SOCKS)
            "wireguard" -> deriveWireGuardOutbound(outbound, settings)
            else -> deriveRawOutbound(outbound)
        }
    }

    private fun deriveVlessOutbound(outbound: JsonObject, settings: JsonObject?): DerivedOutbound {
        val vnext = settings?.findArray("vnext")?.firstObject()
        val endpoint = settings?.takeIf { it.findString("address") != null } ?: vnext
        val user = settings?.takeIf { it.findString("id") != null }
            ?: vnext?.findArray("users")?.firstObject()
            ?: settings
        return DerivedOutbound(
            protocol = Protocol.VLESS,
            address = firstString(endpoint, outbound, "address"),
            port = firstInt(endpoint, outbound, "port"),
            password = firstString(user, outbound, "id"),
            extra = buildMap {
                user?.findString("encryption")?.takeIf { it.isNotBlank() }?.let { put("encryption", it) }
                user?.findString("flow")?.takeIf { it.isNotBlank() }?.let { put("flow", it) }
            },
        )
    }

    private fun deriveVmessOutbound(outbound: JsonObject, settings: JsonObject?): DerivedOutbound {
        val vnext = settings?.findArray("vnext")?.firstObject()
        val endpoint = settings?.takeIf { it.findString("address") != null } ?: vnext
        val user = settings?.takeIf { it.findString("id") != null }
            ?: vnext?.findArray("users")?.firstObject()
            ?: settings
        return DerivedOutbound(
            protocol = Protocol.VMESS,
            address = firstString(endpoint, outbound, "address"),
            port = firstInt(endpoint, outbound, "port"),
            password = firstString(user, outbound, "id"),
            extra = buildMap {
                user?.findString("alterId")?.takeIf { it.isNotBlank() }?.let { put("alterId", it) }
            },
        )
    }

    private fun deriveShadowsocksOutbound(outbound: JsonObject, settings: JsonObject?): DerivedOutbound {
        val server = settings?.takeIf { it.findString("address") != null || it.findString("method") != null }
            ?: settings?.findArray("servers")?.firstObject()
        return deriveServerOutbound(
            outbound = outbound,
            settings = settings,
            protocol = Protocol.SHADOWSOCKS,
            passwordKey = "password",
            extra = buildMap {
                server?.findString("method")?.takeIf { it.isNotBlank() }?.let { put("method", it) }
            },
        )
    }

    private fun deriveHysteriaOutbound(outbound: JsonObject, settings: JsonObject?): DerivedOutbound {
        val streamSettings = outbound.findObject("streamSettings")
        val hysteriaSettings = streamSettings?.findObject("hysteriaSettings")
        val tlsSettings = streamSettings?.findObject("tlsSettings")
        val finalMask = streamSettings?.findObject("finalmask")
        val quicParams = finalMask?.findObject("quicParams")
        val udpHop = quicParams?.findObject("udpHop") ?: hysteriaSettings?.findObject("udphop")
        val udpMask = finalMask?.findArray("udp")?.firstObject()
            ?: streamSettings?.findArray("udpmasks")?.firstObject()
        val udpMaskSettings = udpMask?.findObject("settings")

        return DerivedOutbound(
            protocol = Protocol.HYSTERIA2,
            address = firstString(settings, outbound, "address"),
            port = firstInt(settings, outbound, "port"),
            password = firstString(hysteriaSettings, outbound, "auth"),
            extra = buildMap {
                tlsSettings?.findString("allowInsecure")?.takeIf { it.isNotBlank() }?.let { put(SERVER_EXTRA_HYSTERIA_INSECURE, it) }
                tlsSettings?.findString("pinnedPeerCertSha256")?.takeIf { it.isNotBlank() }?.let { put(SERVER_EXTRA_HYSTERIA_PIN_SHA256, it) }
                udpMask?.findString("type")?.takeIf { it.isNotBlank() }?.let { put(SERVER_EXTRA_HYSTERIA_OBFS, it) }
                udpMaskSettings?.findString("password")?.takeIf { it.isNotBlank() }?.let { put(SERVER_EXTRA_HYSTERIA_OBFS_PASSWORD, it) }
                udpMaskSettings?.findString("packetSize")?.takeIf { it.isNotBlank() }?.let { put(SERVER_EXTRA_HYSTERIA_OBFS_PACKET_SIZE, it) }
                firstString(quicParams, hysteriaSettings, "brutalUp", "up")?.let { put(SERVER_EXTRA_HYSTERIA_UP, it) }
                firstString(quicParams, hysteriaSettings, "brutalDown", "down")?.let { put(SERVER_EXTRA_HYSTERIA_DOWN, it) }
                firstString(udpHop, hysteriaSettings, "ports", "port")?.let { put(SERVER_EXTRA_HYSTERIA_UDP_HOP_PORTS, it) }
                udpHop?.findString("interval")?.takeIf { it.isNotBlank() }?.let { put(SERVER_EXTRA_HYSTERIA_UDP_HOP_INTERVAL, it) }
                hysteriaSettings?.findString("udpIdleTimeout")?.takeIf { it.isNotBlank() }?.let { put(SERVER_EXTRA_HYSTERIA_UDP_IDLE_TIMEOUT, it) }
                firstString(quicParams, hysteriaSettings, "congestion")?.let { put(SERVER_EXTRA_HYSTERIA_CONGESTION, it) }
            },
        )
    }

    private fun deriveAuthenticatedProxyOutbound(
        outbound: JsonObject,
        settings: JsonObject?,
        protocol: Protocol,
    ): DerivedOutbound {
        val server = settings?.findArray("servers")?.firstObject()
        val endpoint = settings?.takeIf { it.findString("address") != null } ?: server
        val account = settings?.takeIf { it.findString("user") != null || it.findString("pass") != null }
            ?: server?.findArray("users")?.firstObject()
        return DerivedOutbound(
            protocol = protocol,
            address = firstString(endpoint, outbound, "address"),
            port = firstInt(endpoint, outbound, "port"),
            password = firstString(account, outbound, "pass"),
            extra = account?.findString("user")
                ?.takeIf { it.isNotBlank() }
                ?.let { mapOf(SERVER_EXTRA_USERNAME to it) }
                .orEmpty(),
        )
    }

    private fun deriveWireGuardOutbound(outbound: JsonObject, settings: JsonObject?): DerivedOutbound {
        val peer = settings?.findArray("peers")?.firstObject()
        val endpoint = peer?.findString("endpoint")?.toEndpoint()
        return DerivedOutbound(
            protocol = Protocol.WIREGUARD,
            address = endpoint?.first.orEmpty(),
            port = endpoint?.second ?: 0,
            password = firstString(settings, outbound, "secretKey"),
            extra = buildMap {
                peer?.findString("publicKey")?.takeIf { it.isNotBlank() }?.let { put(SERVER_EXTRA_WIREGUARD_PUBLIC_KEY, it) }
                peer?.findString("preSharedKey")?.takeIf { it.isNotBlank() }?.let { put(SERVER_EXTRA_WIREGUARD_PRESHARED_KEY, it) }
                settings?.findArray("address")?.stringList()?.takeIf { it.isNotEmpty() }
                    ?.let { put(SERVER_EXTRA_WIREGUARD_ADDRESS, it.joinToString(",")) }
                settings?.findString("mtu")?.takeIf { it.isNotBlank() }?.let { put(SERVER_EXTRA_WIREGUARD_MTU, it) }
                settings?.findArray("reserved")?.stringList()?.takeIf { it.isNotEmpty() }
                    ?.let { put(SERVER_EXTRA_WIREGUARD_RESERVED, it.joinToString(",")) }
                peer?.findString("keepAlive")?.takeIf { it.isNotBlank() }?.let { put(SERVER_EXTRA_WIREGUARD_KEEP_ALIVE, it) }
                peer?.findArray("allowedIPs")?.stringList()?.takeIf { it.isNotEmpty() }
                    ?.let { put(SERVER_EXTRA_WIREGUARD_ALLOWED_IPS, it.joinToString(",")) }
            },
        )
    }

    private fun deriveServerOutbound(
        outbound: JsonObject,
        settings: JsonObject?,
        protocol: Protocol,
        passwordKey: String,
        extra: Map<String, String> = emptyMap(),
    ): DerivedOutbound {
        val server = settings?.takeIf { it.findString("address") != null }
            ?: settings?.findArray("servers")?.firstObject()
            ?: settings
        return DerivedOutbound(
            protocol = protocol,
            address = firstString(server, outbound, "address"),
            port = firstInt(server, outbound, "port"),
            password = firstString(server, outbound, passwordKey),
            extra = extra,
        )
    }

    private fun deriveRawOutbound(outbound: JsonObject): DerivedOutbound = DerivedOutbound(
        protocol = Protocol.RAW,
        address = outbound.findFirstStringRecursive("address").orEmpty(),
        port = outbound.findFirstIntRecursive("port") ?: 0,
        password = outbound.findFirstStringRecursive("id")
            ?: outbound.findFirstStringRecursive("password").orEmpty(),
        extra = emptyMap(),
    )

    private fun firstString(primary: JsonObject?, fallback: JsonObject, key: String): String = primary?.findString(key) ?: fallback.findFirstStringRecursive(key).orEmpty()

    private fun firstString(primary: JsonObject?, fallback: JsonObject?, vararg keys: String): String? {
        for (key in keys) {
            primary?.findString(key)?.takeIf { it.isNotBlank() }?.let { return it }
            fallback?.findString(key)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    private fun firstInt(primary: JsonObject?, fallback: JsonObject, key: String): Int = primary?.findInt(key) ?: fallback.findFirstIntRecursive(key) ?: 0

    private fun String.toEndpoint(): Pair<String, Int>? {
        val value = trim()
        if (value.startsWith('[')) {
            val host = value.substringAfter('[').substringBefore(']')
            val port = value.substringAfter(']', "").removePrefix(":").toValidPortOrNull()
            return if (host.isNotBlank() && port != null) host to port else null
        }
        val host = value.substringBeforeLast(':', "")
        val port = value.substringAfterLast(':', "").toValidPortOrNull()
        return if (host.isNotBlank() && port != null) host to port else null
    }

    private fun parseMetadata(headers: Headers): SubscriptionMetadata = SubscriptionStandardHeaders.parseMetadata(headers)

    private fun parseAppRouting(headers: Headers): SubscriptionAppRouting? = SubscriptionStandardHeaders.parseAppRouting(headers)

    private fun parseRouting(headers: Headers): SubscriptionRouting? = SubscriptionRoutingHeaderParser.parse(headers)

    private fun isJsonContentType(contentType: String?): Boolean = SubscriptionStandardHeaders.isJsonContentType(contentType)

    private fun isPlainTextContentType(contentType: String?): Boolean = SubscriptionStandardHeaders.isPlainTextContentType(contentType)

    private fun decodeBase64ToUtf8(value: String): String? = SubscriptionStandardHeaders.decodeBase64ToUtf8(value)

    private fun Response.permanentRedirectTarget(originalUrl: String): String? {
        val finalUrl = request.url.toString()
        if (finalUrl == originalUrl) return null

        var current: Response? = priorResponse
        while (current != null) {
            if (current.code == 301 || current.code == 308) {
                return finalUrl
            }
            current = current.priorResponse
        }

        return null
    }

    private fun buildHeaderValues(identity: SubscriptionRequestIdentity): SubscriptionRequestHeaderValues = when (identity.mode) {
        SubscriptionUserAgentMode.AUTO -> deviceHeaderValues(identity, userAgent = buildUserAgent())
        SubscriptionUserAgentMode.HAPP -> deviceHeaderValues(identity, userAgent = HAPP_USER_AGENT)
        SubscriptionUserAgentMode.CUSTOM -> customHeaderValues(identity)
    }

    private fun deviceHeaderValues(
        identity: SubscriptionRequestIdentity,
        userAgent: String,
    ): SubscriptionRequestHeaderValues = SubscriptionRequestHeaderValues(
        userAgent = userAgent,
        hardwareId = if (identity.sendHardwareId) deviceIdentity.hardwareId() else null,
        xrayCoreVersion = deviceIdentity.xrayCoreVersion(),
        deviceOs = platformInfo.osName,
        osVersion = platformInfo.osVersion,
        deviceModel = platformInfo.deviceModel,
    )

    private fun customHeaderValues(identity: SubscriptionRequestIdentity): SubscriptionRequestHeaderValues {
        val headers = identity.customHeaders.filter { identity.sendHardwareId || !it.name.trim().equals(SubscriptionStandardHeaders.X_HWID, ignoreCase = true) }
        val hasHardwareIdHeader = headers.any {
            it.name.trim().equals(SubscriptionStandardHeaders.X_HWID, ignoreCase = true)
        }
        return SubscriptionRequestHeaderValues(
            userAgent = identity.customUserAgent.trim().ifBlank { buildUserAgent() },
            hardwareId = if (identity.sendHardwareId && !hasHardwareIdHeader) deviceIdentity.hardwareId() else null,
            xrayCoreVersion = deviceIdentity.xrayCoreVersion(),
            extraHeaders = headers.map { it.name to it.value },
        )
    }

    private fun buildUserAgent(): String {
        val version = deviceIdentity.appVersion()
        return "Material Xray/$version (${platformInfo.osName} ${platformInfo.osVersion}; ${platformInfo.deviceModel})"
    }

    private fun parseTransportPath(streamSettings: JsonObject?): String? {
        val wsSettings = streamSettings?.findObject("wsSettings")
        val xhttpSettings = streamSettings?.findObject("xhttpSettings")
        val httpUpgradeSettings = streamSettings?.findObject("httpupgradeSettings")
        return wsSettings?.findString("path")
            ?: xhttpSettings?.findString("path")
            ?: httpUpgradeSettings?.findString("path")
    }

    private fun parseTransportHost(streamSettings: JsonObject?): String? {
        val wsSettings = streamSettings?.findObject("wsSettings")
        val wsHeaders = wsSettings?.findObject("headers")
        val xhttpSettings = streamSettings?.findObject("xhttpSettings")
        val httpUpgradeSettings = streamSettings?.findObject("httpupgradeSettings")

        return wsSettings?.findString("host")
            ?: wsHeaders?.findString("Host")
            ?: wsHeaders?.findString("host")
            ?: xhttpSettings?.findString("host")
            ?: httpUpgradeSettings?.findString("host")
    }

    private fun parseSecurityServerName(streamSettings: JsonObject?): String? {
        val tlsSettings = streamSettings?.findObject("tlsSettings")
        val realitySettings = streamSettings?.findObject("realitySettings")
        return tlsSettings?.findString("serverName")
            ?: realitySettings?.findString("serverName")
    }

    private fun parseSecurityFingerprint(streamSettings: JsonObject?): String? {
        val tlsSettings = streamSettings?.findObject("tlsSettings")
        val realitySettings = streamSettings?.findObject("realitySettings")
        return tlsSettings?.findString("fingerprint")
            ?: realitySettings?.findString("fingerprint")
    }

    private fun parseSecurityAlpn(streamSettings: JsonObject?): List<String> {
        val tlsSettings = streamSettings?.findObject("tlsSettings")
        val realitySettings = streamSettings?.findObject("realitySettings")
        return tlsSettings?.findArray("alpn")?.stringList()
            ?: realitySettings?.findArray("alpn")?.stringList().orEmpty()
    }

    private fun JsonObject.findElement(name: String): JsonElement? = entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun JsonObject.findObject(name: String): JsonObject? = findElement(name) as? JsonObject

    private fun JsonObject.findArray(name: String): JsonArray? = findElement(name) as? JsonArray

    private fun JsonObject.findString(name: String): String? = (findElement(name) as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.findInt(name: String): Int? = findString(name)?.toIntOrNull()

    private fun JsonArray.firstObject(): JsonObject? = firstOrNull() as? JsonObject

    private fun JsonArray.stringList(): List<String> = mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

    private fun JsonElement.findFirstStringRecursive(name: String): String? = when (this) {
        is JsonObject -> {
            findString(name)
                ?: values.asSequence().mapNotNull { it.findFirstStringRecursive(name) }.firstOrNull()
        }

        is JsonArray -> asSequence().mapNotNull { it.findFirstStringRecursive(name) }.firstOrNull()

        else -> null
    }

    private fun JsonElement.findFirstIntRecursive(name: String): Int? = findFirstStringRecursive(name)?.toIntOrNull()

    private data class DerivedOutbound(
        val protocol: Protocol,
        val address: String,
        val port: Int,
        val password: String,
        val extra: Map<String, String>,
    )

    private companion object {
        private const val HTTP_REQUEST_TIMEOUT = 408
        private const val HTTP_TOO_MANY_REQUESTS = 429

        private object InsecureSubscriptionTrustManager : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    }
}
