
import java.util.Properties

val props = Properties().apply {
    rootProject.file("version.properties").inputStream().use(::load)
}

val major = props.getProperty("major").toInt()
val minor = props.getProperty("minor").toInt()
val patch = props.getProperty("patch").toInt()
val stage = props.getProperty("stage").toString()
val buildNumber = props.getProperty("build").toInt()
val pixel = props.getProperty("pixel")
val appVersionCode = props.getProperty("pixelVersionCode").toInt()

require(major in 0..99)
require(minor in 0..99)
require(patch in 0..99)
require(stage in setOf("alpha", "beta", "rc", "stable"))
require(buildNumber in 1..99)
require(pixel.matches(Regex("[1-9][0-9]*")))
require(appVersionCode in 1..2_100_000_000)

val prerelease = if (stage == "stable") "" else "-$stage.$buildNumber"
val appVersionName = "$major.$minor.$patch$prerelease-pixel$pixel"

extensions.extraProperties["appVersionName"] = appVersionName
extensions.extraProperties["appVersionCode"] = appVersionCode

tasks.register("printAppVersion") {
    description = "Prints the current app version."

    val name = appVersionName
    val code = appVersionCode

    doLast {
        println("VERSION_NAME=$name")
        println("VERSION_CODE=$code")
    }
}

