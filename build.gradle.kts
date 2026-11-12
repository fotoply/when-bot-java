import org.jacoco.core.analysis.Analyzer
import org.jacoco.core.analysis.CoverageBuilder
import org.jacoco.core.analysis.IClassCoverage
import org.jacoco.core.tools.ExecFileLoader

buildscript {
    dependencies {
        classpath("org.jacoco:org.jacoco.core:0.8.13")
    }
}

plugins {
    java
    id("org.springframework.boot") version "4.0.5"
    id("info.solidsoft.pitest") version "1.19.0"
    jacoco
}

group = "dev.fotoply.discord"
version = "1"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

springBoot {
    mainClass.set("dev.fotoply.discord.SpringBot")
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("com.discord4j:discord4j-core:3.3.2")
    implementation("org.springframework.boot:spring-boot-starter:4.0.5")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.19.2")
    implementation("ch.qos.logback:logback-classic:1.5.13")
    implementation("org.xerial:sqlite-jdbc:3.53.0.0")
    implementation("org.jspecify:jspecify:1.0.0")

    testImplementation("org.junit.jupiter:junit-jupiter-api:5.14.3")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.14.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.14.3")
    testImplementation("org.mockito:mockito-core:5.23.0")
    testImplementation("org.mockito:mockito-inline:5.2.0")
    testImplementation("org.mockito:mockito-junit-jupiter:5.23.0")
    testImplementation("org.assertj:assertj-core:3.27.7")
}

tasks.test {
    useJUnitPlatform()
    // Tests for known, not yet fixed issues are @Disabled("Known issue: ..."). To see them fail,
    // run them anyway: ./gradlew test -PrunDisabled
    if (project.hasProperty("runDisabled")) {
        systemProperty("junit.jupiter.conditions.deactivate", "org.junit.*DisabledCondition")
    }
    finalizedBy(tasks.jacocoTestReport)
}

tasks.jar {
    enabled = false
}

tasks.bootJar {
    archiveFileName.set("${project.name}.jar")
}

pitest {
    pitestVersion.set("1.25.9")
    junit5PluginVersion.set("1.2.3")
    // Narrow a run while iterating on survivors: -PpitClasses=...PollStore,...ReadyNotificationService
    targetClasses.set(
        (findProperty("pitClasses") as String?)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: listOf("dev.fotoply.discord.*")
    )
    targetTests.set(listOf("dev.fotoply.discord.*"))
    threads.set(Runtime.getRuntime().availableProcessors())
    outputFormats.set(listOf("HTML", "XML"))
    timestampedReports.set(false)
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)
        html.required.set(true)
        csv.required.set(false)
    }
}

tasks.jacocoTestCoverageVerification {
    dependsOn(tasks.test)
    violationRules {
        rule {
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = "1.0".toBigDecimal()
            }
            limit {
                counter = "BRANCH"
                value = "COVEREDRATIO"
                minimum = "0.99".toBigDecimal()
            }
        }
    }
}

tasks.check {
    dependsOn(tasks.jacocoTestCoverageVerification)
}

fun Project.analyzedMainClassCoverage(): List<IClassCoverage> {
    val execFile = layout.buildDirectory.file("jacoco/test.exec").get().asFile
    if (!execFile.exists()) {
        throw GradleException("JaCoCo exec data not found at: ${execFile.absolutePath}")
    }

    val classDirs = sourceSets.main.get().output.classesDirs.files.filter { it.exists() }
    if (classDirs.isEmpty()) {
        throw GradleException("No compiled main classes found. Run ./gradlew classes first.")
    }

    val execLoader = ExecFileLoader().apply { load(execFile) }
    val coverageBuilder = CoverageBuilder()
    val analyzer = Analyzer(execLoader.executionDataStore, coverageBuilder)
    classDirs.forEach { analyzer.analyzeAll(it) }
    return coverageBuilder.classes.toList()
}

tasks.register("jacocoClassCoverageTable") {
    group = "verification"
    description = "Print per-class JaCoCo line/branch coverage table sorted by line coverage."
    dependsOn(tasks.jacocoTestReport)

    doLast {
        data class CoverageRow(
            val className: String,
            val linePct: Double,
            val lineCovered: Int,
            val lineMissed: Int,
            val branchPct: Double,
            val branchCovered: Int,
            val branchMissed: Int
        )

        fun percent(covered: Int, missed: Int): Double {
            val total = covered + missed
            return if (total == 0) 100.0 else (covered.toDouble() * 100.0 / total.toDouble())
        }

        val rows = mutableListOf<CoverageRow>()
        val classes = project.analyzedMainClassCoverage()
        classes.forEach { klass ->
            val lineCovered = klass.lineCounter.coveredCount
            val lineMissed = klass.lineCounter.missedCount
            val branchCovered = klass.branchCounter.coveredCount
            val branchMissed = klass.branchCounter.missedCount

            rows += CoverageRow(
                className = klass.name,
                linePct = percent(lineCovered, lineMissed),
                lineCovered = lineCovered,
                lineMissed = lineMissed,
                branchPct = percent(branchCovered, branchMissed),
                branchCovered = branchCovered,
                branchMissed = branchMissed
            )
        }

        val sorted = rows.sortedWith(compareBy<CoverageRow> { it.linePct }.thenBy { it.className })
        logger.lifecycle(String.format("%-70s %10s %18s %10s %18s", "Class", "Line %", "Line (C/M)", "Branch %", "Branch (C/M)"))
        logger.lifecycle("-".repeat(132))
        sorted.forEach { row ->
            logger.lifecycle(
                String.format(
                    "%-70s %9.2f%% %8d/%-8d %9.2f%% %8d/%-8d",
                    row.className,
                    row.linePct,
                    row.lineCovered,
                    row.lineMissed,
                    row.branchPct,
                    row.branchCovered,
                    row.branchMissed
                )
            )
        }
    }
}

tasks.register("jacocoUncoveredLinesForClass") {
    group = "verification"
    description = "Print uncovered JaCoCo source lines for one class. Use -PclassName=<fqcn|slash-name>."
    dependsOn(tasks.jacocoTestReport)

    doLast {
        val requestedClass = (findProperty("className") as String?)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw GradleException(
                "Missing required -PclassName. Example: ./gradlew jacocoUncoveredLinesForClass -PclassName=dev.fotoply.discord.listeners.PollInteractionHandler"
            )

        val normalizedClassName = requestedClass.replace('.', '/')
        val allClasses = project.analyzedMainClassCoverage()
        val targetClass = allClasses.firstOrNull { it.name == normalizedClassName }
        if (targetClass == null) {
            val hint = allClasses
                .map { it.name }
                .filter { it.contains(normalizedClassName.substringAfterLast('/')) }
                .sorted()
                .take(8)
            val hintText = if (hint.isEmpty()) "(no close matches)" else hint.joinToString(", ")
            throw GradleException("Class '$requestedClass' not found in JaCoCo report. Close matches: $hintText")
        }

        data class UncoveredLine(
            val lineNumber: Int,
            val missedInstructions: Int,
            val coveredInstructions: Int,
            val missedBranches: Int,
            val coveredBranches: Int
        )

        val uncovered = mutableListOf<UncoveredLine>()
        for (lineNumber in targetClass.firstLine..targetClass.lastLine) {
            val lineCoverage = targetClass.getLine(lineNumber)
            val missedInstructions = lineCoverage.instructionCounter.missedCount
            val coveredInstructions = lineCoverage.instructionCounter.coveredCount
            val missedBranches = lineCoverage.branchCounter.missedCount
            val coveredBranches = lineCoverage.branchCounter.coveredCount

            if (missedInstructions > 0 || missedBranches > 0) {
                uncovered += UncoveredLine(
                    lineNumber = lineNumber,
                    missedInstructions = missedInstructions,
                    coveredInstructions = coveredInstructions,
                    missedBranches = missedBranches,
                    coveredBranches = coveredBranches
                )
            }
        }

        logger.lifecycle("Class: ${targetClass.name}")
        logger.lifecycle("Source: ${targetClass.sourceFileName ?: "(unknown)"}")
        if (uncovered.isEmpty()) {
            logger.lifecycle("No uncovered lines found for this class.")
            return@doLast
        }

        logger.lifecycle(String.format("%-8s %-5s %-5s %-5s %-5s", "Line", "MI", "CI", "MB", "CB"))
        logger.lifecycle("-".repeat(34))
        uncovered.sortedBy { it.lineNumber }.forEach { row ->
            logger.lifecycle(
                String.format(
                    "%-8d %-5d %-5d %-5d %-5d",
                    row.lineNumber,
                    row.missedInstructions,
                    row.coveredInstructions,
                    row.missedBranches,
                    row.coveredBranches
                )
            )
        }
    }
}

