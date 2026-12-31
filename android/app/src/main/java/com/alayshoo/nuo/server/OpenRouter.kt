package com.alayshoo.nuo.server

import com.alayshoo.nuo.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A model on OpenRouter. Prices are USD per million tokens, null when OpenRouter doesn't fix one (its routers). */
data class AiModel(
    val id: String,
    val name: String,
    val provider: Provider,
    val inputPrice: Double?,
    val outputPrice: Double?,
    val context: Long,
    /** Whether it can call tools, which Nuo's chat needs. */
    val tools: Boolean,
    /** When it was added to OpenRouter, epoch seconds. */
    val created: Long,
    /** The reasoning levels it takes, or null if it doesn't reason (or OpenRouter doesn't say). */
    val reasoning: ReasoningLevels? = null,
    /** Whether it takes pictures, which reading photos needs. */
    val images: Boolean = false,
    /** For a speech-to-text model billed by the second: USD per minute of audio. */
    val perMinute: Double? = null,
)

/** How hard a model can be asked to think, from OpenRouter's list. */
data class ReasoningLevels(
    /** The levels to offer, highest first: "none" (off) only where the model can stop reasoning. */
    val efforts: List<String>,
    /** The level it uses when none is set, when OpenRouter says. */
    val default: String?,
)

/** Every level the server accepts, highest first. */
val ReasoningEfforts = listOf("max", "xhigh", "high", "medium", "low", "minimal", "none")

/** "Extra high", "Off". */
fun effortLabel(effort: String): String = when (effort) {
    "max" -> "Max"
    "xhigh" -> "Extra high"
    "high" -> "High"
    "medium" -> "Medium"
    "low" -> "Low"
    "minimal" -> "Minimal"
    "none" -> "Off"
    else -> effort
}

/** Who makes a model: its OpenRouter id prefix, the name to show, and a logo for the main ones. */
data class Provider(val slug: String, val name: String, val logo: Int?) {
    companion object {
        /** The main providers, in the order the picker offers them. */
        val Main = listOf(
            Provider("anthropic", "Anthropic", R.drawable.ic_provider_anthropic),
            Provider("openai", "OpenAI", R.drawable.ic_provider_openai),
            Provider("google", "Google", R.drawable.ic_provider_google),
            Provider("x-ai", "xAI", R.drawable.ic_provider_xai),
            Provider("deepseek", "DeepSeek", R.drawable.ic_provider_deepseek),
            Provider("qwen", "Qwen", R.drawable.ic_provider_qwen),
            Provider("mistralai", "Mistral", R.drawable.ic_provider_mistral),
            Provider("moonshotai", "Moonshot", R.drawable.ic_provider_moonshot),
            Provider("z-ai", "Z.ai", R.drawable.ic_provider_zai),
            Provider("meta-llama", "Meta", R.drawable.ic_provider_meta),
            Provider("minimax", "MiniMax", R.drawable.ic_provider_minimax),
            Provider("nvidia", "NVIDIA", R.drawable.ic_provider_nvidia),
            Provider("amazon", "Amazon", R.drawable.ic_provider_amazon),
            Provider("cohere", "Cohere", R.drawable.ic_provider_cohere),
            Provider("perplexity", "Perplexity", R.drawable.ic_provider_perplexity),
            Provider("openrouter", "OpenRouter", R.drawable.ic_provider_openrouter),
        )
        private val Aliases = mapOf("meta" to "meta-llama")

        /** The provider of [modelId]; [displayName] is OpenRouter's name for the model, which often starts with the provider's. */
        fun of(modelId: String, displayName: String? = null): Provider {
            val slug = modelId.removePrefix("~").substringBefore('/').let { Aliases[it] ?: it }
            Main.firstOrNull { it.slug == slug }?.let { return it }
            val name = displayName?.takeIf { ": " in it }?.substringBefore(": ")
                ?: slug.split('-').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
            return Provider(slug, name, null)
        }
    }
}

/** OpenRouter's public model list: no key needed, so the phone fetches it itself. */
object OpenRouter {
    private const val ModelsUrl = "https://openrouter.ai/api/v1/models"
    private const val SpeechUrl = "https://openrouter.ai/api/v1/models?output_modalities=transcription"
    private const val ZdrUrl = "https://openrouter.ai/api/v1/endpoints/zdr"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun models(): List<AiModel> = withContext(Dispatchers.IO) {
        try {
            client.newCall(Request.Builder().url(ModelsUrl).build()).execute().use { res ->
                if (!res.isSuccessful) throw IOException("OpenRouter answered ${res.code}")
                parseModels(res.body.string())
            }
        } catch (e: IOException) {
            throw ModelsUnavailable(e)
        }
    }

    /**
     * The speech-to-text models dictation can use: only those with an endpoint
     * that keeps nothing (zero data retention), since the server sends audio
     * nowhere else and a model without one would always fail. Newest first.
     */
    suspend fun speechModels(): List<AiModel> = withContext(Dispatchers.IO) {
        try {
            val all = get(SpeechUrl)
            val zdr = get(ZdrUrl)
            parseSpeechModels(all, zdrModelIds(zdr))
        } catch (e: IOException) {
            throw ModelsUnavailable(e)
        }
    }

    private fun get(url: String): String =
        client.newCall(Request.Builder().url(url).build()).execute().use { res ->
            if (!res.isSuccessful) throw IOException("OpenRouter answered ${res.code}")
            res.body.string()
        }

    /** The ids of models with at least one zero-data-retention endpoint. */
    fun zdrModelIds(json: String): Set<String> =
        Json.parseToJsonElement(json).jsonObject["data"]!!.jsonArray.mapNotNull { (it as? JsonObject)?.strOrNull("model_id") }.toSet()

    /** OpenRouter's transcription models that [zdr] lists, newest first. */
    fun parseSpeechModels(json: String, zdr: Set<String>): List<AiModel> =
        Json.parseToJsonElement(json).jsonObject["data"]!!.jsonArray.mapNotNull { e ->
            val o = e.jsonObject
            val id = o.str("id")
            if (id !in zdr) return@mapNotNull null
            val fullName = o.strOrNull("name") ?: id
            val pricing = o["pricing"] as? JsonObject
            val prompt = pricing?.strOrNull("prompt")?.toDoubleOrNull()
            val completion = pricing?.strOrNull("completion")?.toDoubleOrNull()
            // Billed by the second when nothing is charged for what it writes; more than a dollar a minute
            // is a price per something else, so none is shown rather than a wrong one.
            val perMinute = prompt?.takeIf { completion == 0.0 && it >= 0 }?.times(60)?.takeIf { it <= 1.0 }
            AiModel(
                id = id,
                name = fullName.substringAfter(": "),
                provider = Provider.of(id, fullName),
                inputPrice = if (perMinute == null) prompt?.takeIf { it >= 0 }?.times(1_000_000) else null,
                outputPrice = if (perMinute == null) completion?.takeIf { it >= 0 }?.times(1_000_000) else null,
                context = 0,
                tools = false,
                created = o.longOrNull("created") ?: 0,
                perMinute = perMinute,
            )
        }.sortedByDescending { it.created }

    /** The models that answer in text, newest first. */
    fun parseModels(json: String): List<AiModel> =
        Json.parseToJsonElement(json).jsonObject["data"]!!.jsonArray.mapNotNull { e ->
            val o = e.jsonObject
            val outputs = (o["architecture"] as? JsonObject)?.get("output_modalities") as? JsonArray
            if (outputs != null && outputs.none { it.jsonPrimitive.content == "text" }) return@mapNotNull null
            val id = o.str("id")
            val fullName = o.strOrNull("name") ?: id
            val pricing = o["pricing"] as? JsonObject
            val params = (o["supported_parameters"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            AiModel(
                id = id,
                name = fullName.substringAfter(": "),
                provider = Provider.of(id, fullName),
                inputPrice = pricing?.price("prompt"),
                outputPrice = pricing?.price("completion"),
                context = o.longOrNull("context_length") ?: 0,
                tools = "tools" in params,
                created = o.longOrNull("created") ?: 0,
                reasoning = reasoningOf(o["reasoning"] as? JsonObject, params),
                images = ((o["architecture"] as? JsonObject)?.get("input_modalities") as? JsonArray)
                    ?.any { (it as? JsonPrimitive)?.contentOrNull == "image" } == true,
            )
        }.sortedByDescending { it.created }

    /**
     * The levels a model takes. Its `reasoning` object lists them (`supported_efforts`,
     * null for all) and says whether reasoning can be turned off (`mandatory`); a model
     * with only "reasoning" among its parameters takes every level.
     */
    internal fun reasoningOf(r: JsonObject?, params: List<String>): ReasoningLevels? {
        if (r == null && "reasoning" !in params) return null
        val mandatory = (r?.get("mandatory") as? JsonPrimitive)?.booleanOrNull == true
        val listed = (r?.get("supported_efforts") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val efforts = ReasoningEfforts.filter { e ->
            (if (listed != null) e in listed else e != "max") && !(mandatory && e == "none")
        }
        if (efforts.isEmpty()) return null
        return ReasoningLevels(efforts, r?.strOrNull("default_effort")?.takeIf { it in ReasoningEfforts })
    }

    /** Per token as OpenRouter gives it, per million here; negative means variable. */
    private fun JsonObject.price(key: String): Double? = strOrNull(key)?.toDoubleOrNull()?.takeIf { it >= 0 }?.times(1_000_000)
}

/** OpenRouter couldn't be reached, so there is no list to pick from. */
class ModelsUnavailable(cause: Throwable) : Exception("Couldn't reach OpenRouter for its list of models.", cause)

/** "$3 in · $15 out" per million tokens, "$0.0035 a minute" for audio, "Free", or null when the price varies. */
fun AiModel.priceLabel(): String? {
    perMinute?.let { m ->
        // Fractions of a cent: two significant figures, $0.0035.
        return if (m == 0.0) "Free" else "$" + java.math.BigDecimal(m).round(java.math.MathContext(2)).stripTrailingZeros().toPlainString() + " a minute"
    }
    val i = inputPrice ?: return null
    val o = outputPrice ?: return null
    if (i == 0.0 && o == 0.0) return "Free"
    return "${usd(i)} in · ${usd(o)} out"
}

/** "200K context", "1M context". */
fun AiModel.contextLabel(): String = when {
    context >= 1_000_000 -> "${trim(Math.round(context / 100_000.0) / 10.0)}M context"
    context >= 1_000 -> "${context / 1_000}K context"
    else -> "$context context"
}

private fun usd(v: Double): String = when {
    v >= 10 -> "$" + trim(Math.round(v * 10) / 10.0)
    v >= 0.1 -> "$" + trim(Math.round(v * 100) / 100.0)
    else -> "$" + trim(Math.round(v * 1000) / 1000.0)
}

private fun trim(v: Double): String = if (v == Math.floor(v)) v.toLong().toString() else v.toString()
