import org.gradle.api.attributes.java.TargetJvmVersion
import java.util.Properties

plugins {
    base
}

val product = Properties().apply { file("../gradle.properties").inputStream().use(::load) }

allprojects {
    group = "redxax.oxy.remotely"
    version = providers.gradleProperty("remotely.version").getOrElse(product.getProperty("remotely.version"))
}

configure(listOf(project(":fabricModern"), project(":neoforgeModern"))) {
    pluginManager.withPlugin("java") {
        tasks.withType<JavaCompile>().configureEach { options.release.set(21) }
        for (classpath in listOf("compileClasspath", "runtimeClasspath")) {
            configurations.named(classpath) {
                attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25)
            }
        }
    }
}

apply(from = "gradle/releases.gradle")
