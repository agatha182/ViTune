package app.vitune.providers.innertube.requests

import app.vitune.providers.innertube.Innertube
import app.vitune.providers.innertube.models.Context
import app.vitune.providers.innertube.models.PlayerResponse
import app.vitune.providers.innertube.models.bodies.PlayerBody
import app.vitune.providers.utils.runCatchingCancellable
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.util.generateNonceSuspend
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable
private data class VisitorIdBody(
    val context: Context
)

@Serializable
private data class VisitorIdResponse(
    val responseContext: ResponseContext? = null
) {
    @Serializable
    data class ResponseContext(
        val visitorData: String? = null
    )
}

private val visitorDataMutex = Mutex()

@Volatile
private var dynamicVisitorData: String? = null

private suspend fun Innertube.getVisitorData(forceRefresh: Boolean = false): String {
    if (!forceRefresh) {
        dynamicVisitorData?.let { return it }
    }
    return visitorDataMutex.withLock {
        if (!forceRefresh) {
            dynamicVisitorData?.let { return@withLock it }
        }
        val fetched = runCatchingCancellable {
            val ctx = Context.DefaultAndroidVR
            client.post(VISITOR_ID) {
                setBody(VisitorIdBody(context = ctx))
                ctx.apply()
            }.body<VisitorIdResponse>().responseContext?.visitorData
        }?.getOrNull()?.takeIf { it.isNotBlank() }

        if (fetched != null) {
            dynamicVisitorData = fetched
            fetched
        } else {
            dynamicVisitorData ?: Context.DEFAULT_VISITOR_DATA
        }
    }
}

private suspend fun Innertube.executePlayerContext(
    body: PlayerBody,
    context: Context,
    visitorData: String
): PlayerResponse? {
    val effectiveContext = context.copy(
        client = context.client.copy(defaultVisitorData = visitorData)
    )
    logger.info("Trying ${effectiveContext.client.clientName} ${effectiveContext.client.clientVersion} ${effectiveContext.client.platform}")
    val cpn = generateNonceSuspend(16)
    return runCatchingCancellable {
        client.post(if (effectiveContext.client.music) PLAYER_MUSIC else PLAYER) {
            setBody(
                body.copy(
                    context = effectiveContext,
                    cpn = cpn
                )
            )

            effectiveContext.apply()

            parameter("t", generateNonceSuspend(12))
            header("X-Goog-Api-Format-Version", "2")
            parameter("id", body.videoId)
        }.body<PlayerResponse>().also { logger.info("Got $it") }
    }?.getOrNull()?.copy(
        cpn = cpn,
        context = effectiveContext
    )
}

private suspend fun Innertube.tryContexts(
    body: PlayerBody,
    checkIsValid: Boolean,
    vararg contexts: Context
): PlayerResponse? {
    var visitorData = getVisitorData()
    var refreshedOnLoginRequired = false

    contexts.forEach { context ->
        if (!currentCoroutineContext().isActive) return null

        var response = executePlayerContext(body, context, visitorData)
        if (
            !refreshedOnLoginRequired &&
            response?.playabilityStatus?.status == "LOGIN_REQUIRED" &&
            context.client.clientName == "ANDROID_VR"
        ) {
            refreshedOnLoginRequired = true
            val freshVisitorData = getVisitorData(forceRefresh = true)
            if (freshVisitorData != visitorData) {
                visitorData = freshVisitorData
                response = executePlayerContext(body, context, visitorData)
            }
        }

        response
            ?.takeIf { !checkIsValid || it.isValid }
            ?.let { return it }
    }

    return null
}

private val PlayerResponse.isValid
    get() = playabilityStatus?.status == "OK" &&
        streamingData?.adaptiveFormats?.any {
            it.url != null && it.mimeType.startsWith("audio/")
        } == true

suspend fun Innertube.player(
    body: PlayerBody,
    checkIsValid: Boolean = true
): Result<PlayerResponse?>? = runCatchingCancellable {
    tryContexts(
        body = body,
        checkIsValid = checkIsValid,
        Context.DefaultAndroidVR,
        Context.DefaultIOS,
        Context.DefaultVisionOS
    )
}
