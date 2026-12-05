import java.util.Properties

val product = Properties().apply { file("../gradle.properties").inputStream().use(::load) }

allprojects {
    group = "redxax.oxy.remotely"
    version = product.getProperty("remotely.version")
}
