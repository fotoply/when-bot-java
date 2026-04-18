import java.io.StringReader

plugins {
    java
    id("org.springframework.boot") version "4.0.5"
    jacoco
}

group = "dev.fotoply.discord"
version = "1"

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
    finalizedBy(tasks.jacocoTestReport)
}

tasks.jar {
    enabled = false
}

tasks.bootJar {
    archiveFileName.set("${project.name}.jar")
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)
        html.required.set(true)
        csv.required.set(false)
    }
}

tasks.register("jacocoClassCoverageTable") {
    group = "verification"
    description = "Print per-class JaCoCo line/branch coverage table sorted by line coverage."
    dependsOn(tasks.jacocoTestReport)

    doLast {
        val reportFile = layout.buildDirectory.file("reports/jacoco/test/jacocoTestReport.xml").get().asFile
        if (!reportFile.exists()) {
            throw GradleException("JaCoCo XML report not found at: ${reportFile.absolutePath}")
        }

        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }

        val documentBuilder = factory.newDocumentBuilder().apply {
            setEntityResolver { _, _ -> org.xml.sax.InputSource(StringReader("")) }
        }
        val document = documentBuilder.parse(reportFile)
        val classNodes = document.getElementsByTagName("class")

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

        for (i in 0 until classNodes.length) {
            val classNode = classNodes.item(i) as org.w3c.dom.Element
            val className = classNode.getAttribute("name")

            val counters = classNode.getElementsByTagName("counter")
            var lineCovered = 0
            var lineMissed = 0
            var branchCovered = 0
            var branchMissed = 0

            for (j in 0 until counters.length) {
                val counter = counters.item(j) as org.w3c.dom.Element
                when (counter.getAttribute("type")) {
                    "LINE" -> {
                        lineCovered = counter.getAttribute("covered").toInt()
                        lineMissed = counter.getAttribute("missed").toInt()
                    }
                    "BRANCH" -> {
                        branchCovered = counter.getAttribute("covered").toInt()
                        branchMissed = counter.getAttribute("missed").toInt()
                    }
                }
            }

            rows += CoverageRow(
                className = className,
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

