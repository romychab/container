plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.maven.publish) apply false
    alias(libs.plugins.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.dokka) apply false
    alias(libs.plugins.kover) apply false
    alias(libs.plugins.detekt)
}

detekt {
    config.setFrom(files("$rootDir/detekt.yml"))
    baseline = file("$rootDir/detekt-baseline.xml")
    buildUponDefaultConfig = true
    source.setFrom(
        "container/src/commonMain/kotlin",
        "container/src/jvmMain/kotlin",
        "container/src/nativeMain/kotlin",
        "store/src/main/java"
    )
}

// Maven Central counts every uploaded file toward a monthly publishing limit.
// Gradle writes .md5, .sha1, .sha256 and .sha512 checksums for every file,
// signatures included, but Central needs only the file, its .asc signature,
// and its .md5 and .sha1 checksums. The vanniktech plugin stages a release in a
// local repository and uploads that directory at the end of the build, so the
// extra checksums are deleted from it right after each publication is staged.
val unneededChecksum = Regex(""".*\.(asc\.(md5|sha1|sha256|sha512)|sha256|sha512)""")
subprojects {
    tasks.withType<PublishToMavenRepository>().configureEach {
        if (!name.endsWith("ToMavenCentralRepository")) return@configureEach
        doLast {
            val repositoryUrl = repository.url
            // SNAPSHOTs are uploaded straight to the remote repository.
            if (repositoryUrl.scheme != "file") return@doLast
            val pub = publication
            File(repositoryUrl)
                .resolve("${pub.groupId.replace('.', '/')}/${pub.artifactId}/${pub.version}")
                .listFiles()
                .orEmpty()
                .filter { it.name.matches(unneededChecksum) }
                .forEach { it.delete() }
        }
    }
}
