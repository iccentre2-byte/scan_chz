package com.tsd.czsetcollector

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.URI
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager

internal data class BoxRelabelState(val jobId: String, val newCode: String, val description: String)
internal data class BoxRelabelSource(val job: Job, val request: BoxRelabelState?)

/** Trust ONLY the exact certificate paired on the PC screen; not a trust-all manager. */
class PcClient internal constructor(private val config: PcConfig, private val transport: PcHttpTransport) {
    constructor(config: PcConfig) : this(config, createTransport(config))

    companion object {
        private val pcStates = setOf("WAITING_SIGNATURE", "SUBMITTING", "SUBMITTED", "PROCESSING", "VERIFIED",
            "REJECTED", "UNKNOWN", "BLOCKED", "CHECK_REQUIRED", "CANCELLED_LOCAL", "DISAGGREGATED")
        fun validate(c:PcConfig) {
            val u=URI(c.url)
            require(u.scheme=="https" && u.userInfo==null && u.query==null && u.fragment==null &&
                (u.path.isNullOrEmpty()||u.path=="/") && u.port in 1..65535){"Нужен адрес вида https://192.168.1.10:18765"}
            val octets=(u.host?:"").split('.').map{it.toIntOrNull()?:-1}
            require(octets.size==4 && octets.all{it in 0..255} && (octets[0]==10 ||
                octets[0]==192&&octets[1]==168 || octets[0]==172&&octets[1] in 16..31)) {"Используйте локальный IPv4 ПК, не публичный сервер"}
            require(c.pin.matches(Regex("[a-fA-F0-9]{64}"))){"Проверьте SHA-256 сертификата ПК: 64 символа"}
            require(c.key.matches(Regex("[A-Za-z0-9_-]{32,128}"))){"Проверьте ключ подключения к ПК"}
        }
        private fun fingerprint(cert:X509Certificate)=MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            .joinToString(""){"%02x".format(it.toInt() and 255)}

        private fun createTransport(config: PcConfig): PcHttpTransport {
            validate(config)
            val trust=object:X509TrustManager {
                override fun getAcceptedIssuers():Array<X509Certificate> = emptyArray()
                override fun checkClientTrusted(chain:Array<X509Certificate>,authType:String) {throw CertificateException("Not a server")}
                override fun checkServerTrusted(chain:Array<X509Certificate>,authType:String) {
                    if(chain.isEmpty())throw CertificateException("No server certificate")
                    chain[0].checkValidity()
                    if(!fingerprint(chain[0]).equals(config.pin,true))throw CertificateException("Сертификат ПК изменился. Сверьте QR на ПК")
                }
            }
            val ssl=SSLContext.getInstance("TLS");ssl.init(null,arrayOf(trust),SecureRandom())
            val client=OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory,trust)
                .hostnameVerifier{host,session -> host==URI(config.url).host &&
                    try {fingerprint(session.peerCertificates[0] as X509Certificate).equals(config.pin,true)}catch(e:Exception){false}}
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectTimeout(10,TimeUnit.SECONDS).readTimeout(20,TimeUnit.SECONDS).writeTimeout(20,TimeUnit.SECONDS).build()
            return PcHttpTransport(config.url, config.key, client)
        }
    }

    private val gson = Gson()
    init { validate(config) }

    fun ping() {
        val raw = read { transport.get("/v1/ping") }
        try {
            val root = BackupJson.objectValue(BackupJson.parse(raw))
            require(BackupJson.string(root, "version", 64).isNotBlank())
            require(BackupJson.string(root, "signing", 200).isNotBlank())
        } catch (error: Exception) { throw malformed(error) }
    }

    fun status(id: String): Job {
        java.util.UUID.fromString(id)
        return parseReply(read { transport.get("/v1/jobs/$id") }, id)
    }

    internal fun findRelabelSources(old: String): List<BoxRelabelSource> {
        val raw = try { relabelPost("/v1/relabels/lookup", mapOf("old" to old)) }
        catch (error: IOException) { throw diagnostic(error) }
        try {
            val reply = BackupJson.objectValue(BackupJson.parse(raw))
            val requests = reply.getAsJsonArray("requests").associate { value ->
                val request = BackupJson.objectValue(value)
                val id = BackupJson.string(request, "jobId", 36)
                require(BackupJson.string(request, "oldCode", 31) == old)
                val newCode = Codes.normalize(BackupJson.string(request, "newCode", 31))
                val target = request["targetState"]?.takeUnless { it.isJsonNull }?.asString
                val issue = BackupJson.string(request, "issue", 3000)
                val running = BackupJson.boolean(request["running"])
                val started = BackupJson.boolean(request["started"])
                val status = when {
                    target == "VERIFIED" -> "Новый набор сформирован в Честном Знаке."
                    issue.isNotBlank() -> "В помощнике требуется проверка.\n$issue"
                    target != null -> "Новый набор: ${Labels.status(target)}."
                    started && running -> "Помощник ждёт подтверждения расформирования от ЧЗ."
                    started -> "Расформирование начато. Откройте заявку в помощнике."
                    running -> "Помощник проверяет набор перед расформированием."
                    else -> "Заявка на ПК. Ожидает подтверждения с УКЭП."
                }
                id to BoxRelabelState(id, newCode, status)
            }
            return reply.getAsJsonArray("jobs").map { value ->
                val id = BackupJson.string(BackupJson.objectValue(value), "id", 36)
                val job = parseReply(value.toString(), id)
                require(job.setCode == old && job.status in setOf("VERIFIED", "DISAGGREGATED"))
                BoxRelabelSource(job, requests[id])
            }
        } catch (error: Exception) { throw malformed(error) }
    }

    internal fun requestRelabel(job: Job, newScan: String) {
        val expected = Codes.normalize(newScan)
        val raw = try {
            relabelPost("/v1/relabels", mapOf("id" to job.id, "old" to job.setCode, "new" to newScan))
        } catch (error: IOException) {
            if (runCatching { findRelabelSources(job.setCode).any { it.job.id == job.id && it.request?.newCode == expected } }
                    .getOrDefault(false)) return
            throw diagnostic(error)
        }
        try {
            val reply = BackupJson.objectValue(BackupJson.parse(raw))
            require(BackupJson.string(reply, "jobId", 36) == job.id &&
                BackupJson.string(reply, "oldCode", 31) == job.setCode && BackupJson.string(reply, "newCode", 31) == expected)
        } catch (error: Exception) { throw malformed(error) }
    }

    private fun relabelPost(path: String, payload: Map<String, String>): String = try {
        transport.post(path, gson.toJson(payload))
    } catch (error: PcHttpException) {
        if (error.code == 404) throw IllegalStateException("Обновите помощник ПК для замены кода сформированного набора.", error)
        throw diagnostic(error)
    }

    internal fun uploadMarkingDraft(batch: MarkingBatch): Boolean {
        val raw = try {
            transport.post("/v1/marking-drafts", gson.toJson(batch))
        } catch (error: PcHttpException) {
            if (error.code == 404) throw IllegalStateException("Обновите помощник ПК, чтобы передавать полные коды.", error)
            throw diagnostic(error)
        } catch (error: Exception) { throw diagnostic(error) }
        try {
            val reply = BackupJson.objectValue(BackupJson.parse(raw))
            require(BackupJson.string(reply, "id", 36) == batch.id)
            require(BackupJson.integer(reply["count"]) == batch.codes.size)
            return BackupJson.boolean(reply["cleared"])
        } catch (error: Exception) { throw malformed(error) }
    }

    fun publishCatalog(device: String, label: String, entries: List<CatalogEntry>) {
        data class Part(val device: String, val label: String, val snapshot: String, val part: Int,
                        val last: Boolean, val items: List<CatalogEntry>)
        val generation = java.util.UUID.randomUUID().toString()
        val pages = mutableListOf<MutableList<CatalogEntry>>(mutableListOf())
        var packs = 0
        for (entry in entries) {
            if (pages.last().size >= 200 || packs + entry.children.size > 20_000) {
                pages.add(mutableListOf())
                packs = 0
            }
            pages.last().add(entry)
            packs += entry.children.size
        }
        pages.forEachIndexed { index, items ->
            val last = index == pages.lastIndex
            val body = gson.toJson(Part(device, label, generation, index, last, items))
            val reply = catalogRequest("publish", body)
            require(BackupJson.integer(reply["part"]) == index && BackupJson.boolean(reply["complete"]) == last) {
                "ПК не подтвердил копию общей базы."
            }
        }
    }

    fun readCatalog(codes: List<String>, cursor: String?): CatalogPage {
        data class Query(val codes: List<String>, val cursor: String?)
        val reply = catalogRequest("read", gson.toJson(Query(codes, cursor)))
        return gson.fromJson(reply, CatalogPage::class.java)
    }

    internal fun downloadCatalog(previous: CatalogSnapshot?): CatalogSnapshot {
        data class Query(val cursor: String?, val revision: String?, val knownRevision: String?, val snapshot: Boolean = true)
        return downloadCatalog(config.pin, previous) { cursor, revision, known ->
            val reply = catalogRequest("read", gson.toJson(Query(cursor, revision, known)))
            gson.fromJson(reply, CatalogPage::class.java)
        }
    }

    private fun catalogRequest(action: String, body: String): JsonObject = try {
        BackupJson.objectValue(BackupJson.parse(transport.post("/v1/catalog/$action", body)))
    } catch (error: PcHttpException) {
        if (error.code == 404) throw IllegalStateException("Для общей базы обновите помощник на ПК.", error)
        throw diagnostic(error)
    }

    fun confirmsAbsent(id: String): Boolean {
        java.util.UUID.fromString(id)
        return try {
            parseReply(transport.get("/v1/jobs/$id"), id)
            false
        } catch (error: PcHttpException) {
            if (error.code == 404 && error.detail == "Набор с этим UUID ещё не принят на ПК") true
            else throw diagnostic(error)
        } catch (error: Exception) {
            throw diagnostic(error)
        }
    }

    fun upload(job: Job, existingOnly: Boolean = false): Job {
        val payload = gson.toJsonTree(job).asJsonObject.apply {
            remove("transferStarted")
            remove("fullCodesOnPc")
        }
        val path = if (existingOnly) "/v1/jobs/full-codes" else "/v1/jobs"
        val raw = try { transport.post(path, gson.toJson(payload)) }
        catch (error: PcHttpException) {
            if (existingOnly && error.code == 404) throw IllegalStateException(
                "Полные коды остаются на ТСД. Нужен обновлённый помощник с этим набором в очереди.", error)
            throw diagnostic(error)
        }
        catch (error: IOException) {
            if (!PcHttpTransport.recoverable(error)) throw diagnostic(error)
            // A lost POST response may follow a durable enqueue. Never resend; look up this UUID.
            try { return matching(job, parseReply(transport.get("/v1/jobs/${job.id}"), job.id)) }
            catch (lookup: Exception) {
                val writeMessage = diagnostic(error).message.orEmpty()
                val readMessage = diagnostic(lookup).message.orEmpty()
                val detail = if (writeMessage == readMessage) writeMessage
                    else "Передача. $writeMessage Проверка приёма. $readMessage"
                throw PcUnconfirmedTransferException("Передача на ПК не подтверждена. Повторная передача не выполнялась. " +
                    detail, lookup)
            }
        } catch (error: Exception) { throw diagnostic(error) }
        return matching(job, parseReply(raw, job.id, job.fullCodes?.size))
    }

    private fun matching(original: Job, reply: Job): Job {
        require(reply.schemaVersion == original.schemaVersion && reply.id == original.id && reply.inn == original.inn &&
            reply.environment == original.environment && reply.pg == original.pg && reply.template == original.template &&
            reply.setCode == original.setCode && reply.children.size == original.children.size &&
            reply.children.toSet() == original.children.toSet()) { "ПК вернул другой состав. Ответ не принят; очередь сохранена" }
        return reply
    }

    private fun parseReply(raw: String, id: String, expectedFullCount: Int? = null): Job {
        try {
            val root = BackupJson.objectValue(BackupJson.parse(raw))
            BackupJson.keys(root, setOf("schemaVersion", "id", "environment", "inn", "pg", "template", "setCode", "children", "status", "detail", "documentId"),
                setOf("payloadHash", "updated", "uploaded", "fullCodesAccepted"))
            require(BackupJson.string(root, "id", 36) == id) { "Ответ для другого задания" }
            require(BackupJson.string(root, "status", 64) in pcStates) { "Неизвестный статус ПК" }
            root["payloadHash"]?.let { require(BackupJson.string(root, "payloadHash", 64).matches(Regex("[a-fA-F0-9]{64}"))) }
            root["updated"]?.let { require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber && it.asDouble.isFinite() && it.asDouble >= 0) }
            root["uploaded"]?.let { BackupJson.boolean(it) }
            root["documentId"].takeUnless { it.isJsonNull }?.let { require(BackupJson.string(root, "documentId", 512).isNotBlank()) }
            if (BackupJson.string(root, "status") in setOf("SUBMITTED", "PROCESSING")) require(!root["documentId"].isJsonNull) { "Нет номера документа ЧЗ" }
            val received = root.remove("fullCodesAccepted")?.let {
                require(expectedFullCount != null && BackupJson.integer(it) == expectedFullCount)
                true
            }
            root.remove("payloadHash"); root.remove("updated"); root.addProperty("uploaded", true)
            val snapshot = JsonObject().apply { add("jobs", JsonArray().apply { add(root) }) }
            return QueueBackup.parsePayload(gson.toJson(snapshot)).jobs.single().copy(fullCodesOnPc = received)
        } catch (error: Exception) { throw malformed(error) }
    }

    private fun malformed(error: Exception) = PcResponseException("Помощник ПК вернул неполный или некорректный ответ. " +
        "Ответ не принят; обновите помощник ПК и проверьте подключение.", error)

    private fun read(block: () -> String): String = try { block() } catch (error: Exception) { throw diagnostic(error) }

    private fun diagnostic(error: Exception): Exception {
        if (error is PcResponseException) return error
        if (error is PcHttpException) return IllegalStateException(when (error.code) {
            401, 403 -> "Помощник ПК отклонил ключ подключения. Покажите его QR на ПК и подключите ТСД заново."
            404 -> "Помощник ПК не нашёл этот набор. Проверьте, что открыт прежний помощник и его очередь."
            else -> "Помощник ПК: HTTP ${error.code}. ${error.detail}"
        }, error)
        if (error is SSLException) return IllegalStateException("Сертификат помощника ПК не подтверждён. Сверьте QR подключения на ПК; защита соединения сохранена.", error)
        if (error is IOException) return IllegalStateException((if (error is SocketTimeoutException) "Помощник ПК не ответил вовремя. "
            else "Соединение с помощником ПК прервалось. ") + "Оставьте помощник открытым, проверьте общую Wi-Fi сеть и адрес ПК. Очередь сохранена.", error)
        return error
    }
}

internal class PcUnconfirmedTransferException(message: String, cause: Throwable) : IllegalStateException(message, cause)
