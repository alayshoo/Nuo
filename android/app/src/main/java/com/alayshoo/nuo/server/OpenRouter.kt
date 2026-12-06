package com.alayshoo.nuo.server

import com.alayshoo.nuo.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
)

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

    /** The models that answer in text, newest first. */
    fun parseModels(json: String): List<AiModel> =
        Json.parseToJsonElement(json).jsonObject["data"]!!.jsonArray.mapNotNull { e ->
            val o = e.jsonObject
            val outputs = (o["architecture"] as? JsonObject)?.get("output_modalities") as? JsonArray
            if (outputs != null && outputs.none { it.jsonPrimitive.content == "text" }) return@mapNotNull null
            val id = o.str("id")
            val fullName = o.strOrNull("name") ?: id
            val pricing = o["pricing"] as? JsonObject
            AiModel(
                id = id,
                name = fullName.substringAfter(": "),
                provider = Provider.of(id, fullName),
                inputPrice = pricing?.price("prompt"),
                outputPrice = pricing?.price("completion"),
                context = o.longOrNull("context_length") ?: 0,
                tools = (o["supported_parameters"] as? JsonArray)?.any { it.jsonPrimitive.content == "tools" } == true,
                created = o.longOrNull("created") ?: 0,
            )
        }.sortedByDescending { it.created }

    /** Per token as OpenRouter gives it, per million here; negative means variable. */
    private fun JsonObject.price(key: String): Double? = strOrNull(key)?.toDoubleOrNull()?.takeIf { it >= 0 }?.times(1_000_000)
}

/** OpenRouter couldn't be reached, so there is no list to pick from. */
class ModelsUnavailable(cause: Throwable) : Exception(cause.message, cause)

/** "$3 in · $15 out" per million tokens, "Free", or null when the price varies. */
fun AiModel.priceLabel(): String? {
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
