import io.ktor.serialization.gson.*
import controller.debug.debugModule
import controller.ig.igModule
import controller.terminology.terminologyModule
import controller.uptime.uptimeModule
import controller.validation.ValidationResponseConfig
import controller.validation.configureValidationMessageSerialization
import controller.validation.validationModule
import controller.version.versionModule
import desktop.launchLocalApp
import io.ktor.server.application.*
import io.ktor.server.plugins.callloging.*

import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.http.*
import io.ktor.server.http.content.*
import io.ktor.serialization.jackson.*

import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.hl7.fhir.utilities.http.ManagedWebAccess

/**
 * Entry point of the application.
 */
fun Application.module() {


    // Any DB initialization or logging initialization will go here.

    // Initialize
    ManagedWebAccess.loadFromFHIRSettings()

    val starting: (Application) -> Unit = { log.info("Application starting: $it") }
    val started: (Application) -> Unit = {
        log.info("Application started: $it")
        if (runningAsDesktopStandalone) {
        launchLocalApp()
    }
    }
    val stopping: (Application) -> Unit = { log.info("Application stopping: $it") }
    var stopped: (Application) -> Unit = {}

    stopped = {
        log.info("Application stopped: $it")
        environment.monitor.unsubscribe(ApplicationStarting, starting)
        environment.monitor.unsubscribe(ApplicationStarted, started)
        environment.monitor.unsubscribe(ApplicationStopping, stopping)
        environment.monitor.unsubscribe(ApplicationStopped, stopped)
    }

    environment.monitor.subscribe(ApplicationStarted, starting)
    environment.monitor.subscribe(ApplicationStarted, started)
    environment.monitor.subscribe(ApplicationStopping, stopping)
    environment.monitor.subscribe(ApplicationStopped, stopped)

    // Now we call to a main with the dependencies as arguments.
    // Separating this function with its dependencies allows us to provide several modules with
    // the same code and different data-sources living in the same application,
    // and to provide mocked instances for doing integration tests.
    setup()
}

/**
 * Application extension function where we configure Ktor application with features, interceptors and routing.
 */
fun Application.setup() {

    install(CallLogging)
    {

    }

    install(CORS) {
        allowMethod(HttpMethod.Options)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.AccessControlAllowOrigin)
        allowNonSimpleContentTypes = true
        allowCredentials = true
        allowSameOrigin = true
        allowHost("*", listOf("http", "https"))
    }

    install(Compression) {
        gzip()
    }

    val validationResponseConfig = ValidationResponseConfig.fromEnvironment()
    if (!validationResponseConfig.isDefault) {
        log.info("Trimming validation responses: $validationResponseConfig")
    }

    install(ContentNegotiation) {
        gson {
            setPrettyPrinting()
            configureValidationMessageSerialization(validationResponseConfig)
        }
    }

    routing {
        igModule()
        versionModule()
        debugModule()
        validationModule()
        terminologyModule()
        uptimeModule()

        get("/") {
            call.respondText(
                this::class.java.classLoader.getResource("static-content/index.html")!!.readText(),
                ContentType.Text.Html
            )
        }


        get("/validator-wrapper.js") {
            call.respondText(
                this::class.java.classLoader.getResource("validator-wrapper.js")!!.readText(),
                ContentType.Text.JavaScript
            )
        }

        staticResources("/", "static-content")
    }
}