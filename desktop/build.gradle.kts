import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.compose") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("org.jetbrains.compose") version "1.12.2"
}

// Gleiche Versionsnummer wie die Fire-TV-App (aus app/build.gradle.kts).
val appGradle = file("../app/build.gradle.kts").readText()
val appVersionCode = Regex("""versionCode\s*=\s*(\d+)""").find(appGradle)!!.groupValues[1]
val appVersionName = Regex("""versionName\s*=\s*"([^"]+)"""").find(appGradle)!!.groupValues[1]
version = appVersionName

// Java 25, für die App und die Prüfungen dasselbe. Bis 17 (und 21, 23) ging Java vor jeder Aufgabe der Oberfläche durch den Aufrufstapel und brauchte dafür eine Sperre, die es
// für alles nur einmal gibt. Alle 5 s räumt es darunter Speicher weg: Der Faden, der die Bilder zeichnet, stand dann 50 bis 110 ms (Messung 02.01., 207e2da). Ab 24 ist das weg.
kotlin {
    jvmToolchain(25)
    compilerOptions {
        optIn.add("kotlin.io.encoding.ExperimentalEncodingApi")
        optIn.add("androidx.compose.ui.ExperimentalComposeUiApi")
        optIn.add("androidx.compose.foundation.ExperimentalFoundationApi")
    }
}

// Nur die Versionsnummer (für die Update-Prüfung) in die Ressourcen. Bewusst KEINE Schlüssel oder Zugangsdaten:
// die App enthält keine; sie kommen nur vom Nutzer oder aus seiner übertragenen Sicherung.
val keyResources = layout.buildDirectory.dir("generated/keys")
val writeKeys by tasks.registering {
    val versionName = appVersionName
    inputs.property("version", versionName)
    outputs.dir(keyResources)
    doLast {
        val file = keyResources.get().file("app.version").asFile
        file.parentFile.mkdirs()
        file.writeText(versionName)
    }
}

sourceSets {
    main {
        resources.srcDir(writeKeys)
        // Gewichte der Spracherkennung (dna/speech.bin), dieselben wie in der App.
        resources.srcDir("../app/src/main/resources")
        // Leser und Hilfen aus der Fire-TV-App mitbenutzen (reines Kotlin, kein Android).
        kotlin.srcDir("../app/src/main/java")
        kotlin.include(
            "de/ayutv/desktop/**",
            "de/ayutv/DispatcherNudge.kt",
            "de/ayutv/data/parse/M3uParser.kt",
            "de/ayutv/data/parse/XtreamParsing.kt",
            "de/ayutv/data/parse/XmltvParser.kt",
            "de/ayutv/data/parse/EpgSources.kt",
            "de/ayutv/data/parse/EpgMatcher.kt",
            "de/ayutv/data/parse/GuideChoice.kt",
            "de/ayutv/data/parse/GuidePlausibility.kt",
            "de/ayutv/data/parse/StreamGuideCheck.kt",
            "de/ayutv/data/parse/StreamEvidence.kt",
            "de/ayutv/data/parse/SportKinds.kt",
            "de/ayutv/data/parse/Hid.kt",
            "de/ayutv/data/parse/EventNames.kt",
            "de/ayutv/data/parse/Episodes.kt",
            "de/ayutv/data/parse/ChannelVariants.kt",
            "de/ayutv/data/parse/Countries.kt",
            "de/ayutv/data/parse/CatchupUrls.kt",
            "de/ayutv/data/parse/KeyRescue.kt",
            "de/ayutv/data/parse/SparseSync.kt",
            "de/ayutv/data/parse/PlaylistIdentity.kt",
            "de/ayutv/data/parse/StreamingApps.kt",
            "de/ayutv/data/parse/StreamBadges.kt",
            "de/ayutv/data/parse/ProgrammeGenre.kt",
            "de/ayutv/data/remote/SyncMerge.kt",
            "de/ayutv/data/parse/OpenSubtitlesParsing.kt",
            "de/ayutv/data/parse/Srt.kt",
            "de/ayutv/data/parse/ProgrammeText.kt",
            "de/ayutv/data/parse/Teams.kt",
            "de/ayutv/data/parse/WordPattern.kt",
            "de/ayutv/data/parse/ChannelQuality.kt",
            "de/ayutv/data/sport/LiveScores.kt",
            "de/ayutv/data/sport/MatchHints.kt",
            "de/ayutv/data/sport/Crests.kt",
            "de/ayutv/data/sport/NationalTeams.kt",
            "de/ayutv/data/sport/Venues.kt",
            "de/ayutv/data/sport/IntlScores.kt",
            "de/ayutv/data/MinQuality.kt",
            "de/ayutv/data/UserAgent.kt",
            "de/ayutv/data/reminders/Declined.kt",
            "de/ayutv/data/sport/LeagueTable.kt",
            "de/ayutv/data/net/VpnGuard.kt",
            "de/ayutv/data/net/AnswerLimit.kt",
            "de/ayutv/data/net/LoadCalls.kt",
            "de/ayutv/data/net/StrongTls.kt",
            "de/ayutv/data/parental/PinLock.kt",
            "de/ayutv/data/net/OnlyEncrypted.kt",
            "de/ayutv/data/net/Shield.kt",
            "de/ayutv/data/net/AppProxy.kt",
            "de/ayutv/data/net/ProxyChain.kt",
            "de/ayutv/data/net/ProxyCheck.kt",
            "de/ayutv/data/net/ProxySpeedTest.kt",
            "de/ayutv/data/net/SpeedStats.kt",
            "de/ayutv/data/net/SecureNet.kt",
            "de/ayutv/data/net/NetError.kt",
            "de/ayutv/data/net/ProviderTls.kt",
            "de/ayutv/data/net/EncryptedVideo.kt",
            "de/ayutv/data/net/EncryptionSearch.kt",
            "de/ayutv/data/net/OpenStretch.kt",
            "de/ayutv/data/net/HomeNetwork.kt",
            "de/ayutv/data/net/DlnaCast.kt",
            "de/ayutv/data/net/DlnaRelay.kt",
            // Von DlnaRelay benutzt (umverpackte Filme; die native Bibliothek gibt es nur in der Android-App).
            "de/ayutv/data/net/Remux.kt",
            "de/ayutv/data/net/RemuxSession.kt",
            "de/ayutv/data/net/HttpRangeSource.kt",
            "de/ayutv/data/net/TsSplitter.kt",
            "de/ayutv/player/SpeechSync.kt",
            "de/ayutv/player/SpeechNet.kt",
            // DNA Engine: Leser für TS, MKV, MP4, HLS (reines Kotlin, gleich auf Android und Windows).
            "de/ayutv/player/HevcSps.kt",
            "de/ayutv/player/dna/engine/Media.kt",
            "de/ayutv/player/dna/engine/ByteSource.kt",
            "de/ayutv/player/dna/engine/Container.kt",
            "de/ayutv/player/dna/engine/TextIndex.kt",
            "de/ayutv/player/dna/engine/MkvDemuxer.kt",
            "de/ayutv/player/dna/engine/Mp4Demuxer.kt",
            "de/ayutv/player/dna/engine/AviDemuxer.kt",
            "de/ayutv/player/dna/engine/AviFrames.kt",
            "de/ayutv/player/dna/engine/Hls.kt",
            "de/ayutv/player/dna/engine/HlsSound.kt",
            // Aufnahmen: HLS als durchgehende Datei, nach einem Abbruch nichts doppelt.
            "de/ayutv/player/dna/engine/HlsCopy.kt",
            "de/ayutv/player/dna/engine/TsWriter.kt",
            "de/ayutv/player/TsContinuity.kt",
            "de/ayutv/player/TsReplayFilter.kt",
            "de/ayutv/player/dna/engine/SpareAudio.kt",
            "de/ayutv/player/dna/engine/TsDemuxer.kt",
            "de/ayutv/player/dna/engine/DvbSi.kt",
            "de/ayutv/player/dna/engine/Teletext.kt",
            "de/ayutv/player/dna/engine/AudioFramer.kt",
            "de/ayutv/player/dna/engine/VideoConfig.kt",
            "de/ayutv/player/dna/engine/DolbyVision.kt",
            "de/ayutv/player/dna/engine/DolbyVisionColor.kt",
            "de/ayutv/player/dna/engine/DnaLog.kt",
            "de/ayutv/player/dna/engine/DnaReader.kt",
            "de/ayutv/player/dna/engine/LiveTimeline.kt",
            "de/ayutv/player/dna/engine/TimelineJump.kt",
            "de/ayutv/player/dna/engine/KeyTarget.kt",
            // Gleichmäßiges Bild und Ton zu seiner Zeit: dieselben Regeln wie auf dem Fire TV.
            "de/ayutv/player/dna/engine/SteadyClock.kt",
            "de/ayutv/player/dna/engine/LateSkip.kt",
            "de/ayutv/player/dna/engine/DecoderContest.kt",
            "de/ayutv/player/dna/engine/HandoverTime.kt",
            "de/ayutv/player/dna/engine/DisplayPace.kt",
            "de/ayutv/player/dna/engine/LeadKeeper.kt",
            "de/ayutv/player/dna/engine/UsualCosts.kt",
            "de/ayutv/player/dna/engine/SparePictures.kt",
            "de/ayutv/player/dna/engine/Splice.kt",
            "de/ayutv/player/dna/engine/InterlaceFlow.kt",
            "de/ayutv/player/dna/engine/AudioDrift.kt",
            "de/ayutv/player/dna/engine/SoundAhead.kt",
            "de/ayutv/player/dna/engine/PcmStretch.kt",
            // Von DnaReader benutzt (Ablehnungen des Anbieters, Wartezeit).
            "de/ayutv/player/dna/engine/ProviderRefusal.kt",
            "de/ayutv/player/dna/engine/StreamStop.kt",
            // Sender, der nicht anläuft: wie lange warten, wann eine andere Fassung nehmen, wann es von selbst weitergeht.
            "de/ayutv/player/dna/engine/LiveStart.kt",
            "de/ayutv/player/LiveRetry.kt",
            "de/ayutv/player/RecordVersions.kt",
            "de/ayutv/player/dna/engine/SenderCheck.kt",
            "de/ayutv/player/dna/engine/VpnRefusal.kt",
            "de/ayutv/player/dna/engine/NetworkPrefetch.kt",
            "de/ayutv/player/dna/engine/SupplyTrace.kt",
            "de/ayutv/player/dna/engine/NetRate.kt",
            "de/ayutv/player/dna/engine/DnaProbe.kt",
            "de/ayutv/player/dna/engine/DvbDecoder.kt",
            "de/ayutv/player/dna/engine/PgsImages.kt",
            "de/ayutv/player/SubtitleSync.kt",
            "de/ayutv/player/SubtitleAlign.kt",
            "de/ayutv/player/SparseAlign.kt",
            "de/ayutv/data/setup/BackupCrypto.kt",
            "de/ayutv/data/setup/OpenSubtitlesCheck.kt",
            // Einstellungen: aufklappbare Abschnitte wie auf dem Fire TV.
            "de/ayutv/ui/components/Sections.kt",
            // Übersetzer: Modelle, Rechenkern, Sätze und Namen, DeepL, Texterkennung (gleich wie in der App).
            "de/ayutv/data/Attempt.kt",
            "de/ayutv/data/Languages.kt",
            "de/ayutv/data/repo/Translator.kt",
            "de/ayutv/data/translate/MtModels.kt",
            "de/ayutv/data/translate/TranslationModel.kt",
            "de/ayutv/data/translate/KernMtModel.kt",
            "de/ayutv/data/translate/UnigramTokenizer.kt",
            "de/ayutv/data/translate/kern/*.kt",
            "de/ayutv/data/translate/SubtitleSentences.kt",
            "de/ayutv/data/translate/SubtitleContext.kt",
            "de/ayutv/data/translate/SubtitleTranslator.kt",
            "de/ayutv/data/translate/TranslationNames.kt",
            "de/ayutv/data/translate/DeepLTranslator.kt",
            "de/ayutv/data/translate/DeepLUsage.kt",
            "de/ayutv/data/translate/GrayImage.kt",
            "de/ayutv/data/translate/OcrReader.kt",
            "de/ayutv/player/SubtitleLines.kt",
            // Verschlüsselung: eigene Dateien, Aufnahmen und die Verbindung im Heimnetz (gleich wie in der App).
            "de/ayutv/data/setup/LocalLink.kt",
            "de/ayutv/data/setup/LinkPage.kt",
            "de/ayutv/data/setup/LinkEndpoint.kt",
            "de/ayutv/data/security/Seal.kt",
            "de/ayutv/data/security/SealedMedia.kt",
            "de/ayutv/data/Redaction.kt",
            "de/ayutv/ui/live/BlockMove.kt",
        )
    }
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")
    // DNA Engine für Windows: eigene Leser (aus der Android-App) + FFmpeg-Decoder (Bild mit D3D11VA, Ton).
    val ffmpeg = "7.1-1.5.11"
    implementation("org.bytedeco:ffmpeg:$ffmpeg")
    runtimeOnly("org.bytedeco:ffmpeg:$ffmpeg:windows-x86_64")
    runtimeOnly("org.bytedeco:javacpp:1.5.11:windows-x86_64")
    // Tests laufen unter Linux.
    testRuntimeOnly("org.bytedeco:ffmpeg:$ffmpeg:linux-x86_64")
    testRuntimeOnly("org.bytedeco:javacpp:1.5.11:linux-x86_64")
    // Fire-TV-Fernbedienung: Windows-Schnittstellen (Raw Input, Tastatur-Hook).
    implementation("net.java.dev.jna:jna-jpms:5.16.0")
    implementation("net.java.dev.jna:jna-platform-jpms:5.16.0")
    // XmlPullParser gibt es unter Android eingebaut, hier aus kxml2.
    implementation("net.sf.kxml:kxml2:2.3.0")
    // QR-Code für das Handy als Fernbedienung.
    implementation("com.google.zxing:core:3.5.4")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

/**
 * So läuft Java in der App und in den Tests. Aufgeräumt wird nebenher: Die Zeichenbibliothek verlangt es alle 30 s, sobald Bilder laufen (Skiko, FrameWatcher), und von selbst
 * kommt es auch. Mit dem üblichen Verfahren (G1) stand dabei alles, zuletzt noch 3 bis 8 ms: Fiel das auf eine Zeichnung, kam das Bild 11 bis 21 ms nach seinem Ton (53321707841,
 * 53337239616). Shenandoah räumt fast alles nebenher auf und hält höchstens 1 ms an, auch wenn mehr Sender und Filme im Speicher liegen (bei G1 mit 600 MB bis 60 ms).
 *
 * Von sich aus ließe es den Speicher dafür voll laufen (bis 830 statt 290 MB). Deshalb räumt es alle 5 s das Junge weg, gibt Leeres nach 5 s an Windows zurück und strebt 512 MB
 * an. Darf es für kurze Zeit mehr (2 GB), muss auch beim Einlesen großer Listen niemand auf freien Speicher warten.
 *
 * Und Java übersetzt jede Methode, die oft läuft. Von sich aus lässt es alle über 8000 Byte aus, sie bleiben für immer langsam. Die Oberfläche des Players
 * (PlayerScreen) hat 13.575, und sie läuft auf dem Faden, der auch die Bilder zeichnet.
 */
val javaOptionen = listOf("-XX:+UseShenandoahGC", "-XX:ShenandoahGCMode=generational", "-Xmx2g", "-XX:SoftMaxHeapSize=512m",
    "-XX:+UnlockExperimentalVMOptions", "-XX:ShenandoahGuaranteedYoungGCInterval=5000", "-XX:ShenandoahUncommitDelay=5000", "-XX:-DontCompileHugeMethods",
    // FFmpeg und die Windows-Schnittstellen sind kein Java. Ohne das warnt es bei jedem Start.
    "--enable-native-access=ALL-UNNAMED")

compose.desktop {
    application {
        mainClass = "de.ayutv.desktop.MainKt"
        jvmArgs += javaOptionen + "-Dfile.encoding=UTF-8"
        // Sonst bekäme die App das Java, mit dem gerade gebaut wird.
        val java25 = javaToolchains.launcherFor(java.toolchain).get().metadata.installationPath.asFile
        javaHome = java25.path
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            packageName = "DnA-TV"
            // Windows verlangt Hauptversion > 0: 1.0.<Build der Fire-TV-App>.
            packageVersion = "1.0.$appVersionCode"
            description = "DnA-TV für Windows"
            vendor = "DnA-TV"
            // Alle bis auf die zwei, mit denen man Java selbst verpackt: Ohne beigelegte Bausteine (Temurin ab 24) gibt jlink sie nicht weiter.
            modules(*(Regex("MODULES=\"([^\"]*)\"").find(java25.resolve("release").readText())!!.groupValues[1].split(" ") - setOf("jdk.jlink", "jdk.jpackage")).toTypedArray())
            windows {
                menu = true
                menuGroup = "DnA-TV"
                shortcut = true
                dirChooser = true
                perUserInstall = true
                upgradeUuid = "6f1c6b0e-3c52-4c8e-9d0a-5b8f2f6a7d41"
                iconFile.set(project.file("icons/dna-tv.ico"))
            }
        }
    }
}

tasks.test {
    useJUnit()
    // Was nicht stimmt, steht sonst nur im Bericht, und im Protokoll bloß die Zeile.
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    // Genau wie die App selbst: Reicht der Speicher hier nicht, reicht er dort auch nicht.
    jvmArgs(javaOptionen)
    // Für die Messung: Wann hielt Java selbst alles an, und wann gab es Speicher an Windows zurück (WindowsSoundTest)?
    // Dazu, wie viel Speicher es beim Übersetzen brauchte. Die lange Methode der Messung nahm 300 MB, die größte der App 34: Was die Messung braucht, darf das Ergebnis nicht verfälschen.
    if (System.getenv("DNA_TONKARTE") != null) jvmArgs("-Xlog:safepoint=info,gc=info:file=build/halte.log:uptimenanos", "-XX:CompileCommand=quiet", "-XX:CompileCommand=memstat,*.*",
        "-XX:CompileCommand=MemLimit,*WindowsSoundTest*.*,40m~stop")
    // Mit echten Modellen und mit Tonkarte: zeigen, was übersetzt bzw. gemessen wurde.
    if (System.getenv("DNA_MODELLE") != null || System.getenv("DNA_TONKARTE") != null) testLogging.showStandardStreams = true
}
