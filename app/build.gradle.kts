import java.security.MessageDigest
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    jvmToolchain(17)
}

// Версия приложения в одном месте: она попадает и в пакеты, и в имя
// собранного jar-а, а разъехавшись, эти два числа врут о одном и том же.
val appVersion = "0.2.0"

// --- Ядро: библиотека и биндинги из одной сборки ---------------------------
//
// Собирает `ratatosk-core/tools/build-desktop.sh`: он кладёт библиотеку в
// `<out>/resources/<префикс JNA>/`, а биндинги, сгенерированные по этой же
// библиотеке, — в `<out>/kotlin/`. Оба каталога подключаются к sourceSet
// ниже, так что руками ничего не копируется, а в `src/` сгенерированного нет.
//
// Признаки ядра — `ratatosk.features` в gradle.properties (или -P...).
//
// Ядро закреплено: `ratatosk.core.tag` и `ratatosk.core.commit` в
// gradle.properties называют выпуск, с которым этот клиент проверен, и
// сборка ядра сверяет с ним HEAD каталога ядра. Рабочее дерево ядра правится
// параллельно и может в любой момент не собраться или сменить привязки —
// поэтому по умолчанию берётся не оно, а отдельная копия на теге,
// `../ratatosk-core-<тег>` (её заводит и передвигает tools/pin-core.sh).
//
// Собрать с другим ядром (например, с рабочим, проверяя его новую версию):
//   -Pratatosk.core.dir=../ratatosk-core -Pratatosk.core.unpinned=true

val coreTag: String = providers.gradleProperty("ratatosk.core.tag").get()
val coreCommit: String = providers.gradleProperty("ratatosk.core.commit").get()
val coreUnpinned: Boolean = providers.gradleProperty("ratatosk.core.unpinned").map { it.toBoolean() }.getOrElse(false)
val coreDir: File = providers.gradleProperty("ratatosk.core.dir")
    .map { rootDir.resolve(it) }
    .getOrElse(rootDir.resolve("../ratatosk-core-$coreTag"))
val coreFeatures: String = providers.gradleProperty("ratatosk.features").getOrElse("")

fun Exec.configureCoreBuild(outDir: Provider<Directory>, target: String?, bluetooth: Boolean = true) {
    group = "ratatosk"
    workingDir = coreDir
    // Отладочные символы в дистрибутиве ни к чему, а весят больше самой
    // библиотеки. Через окружение — чтобы не править профиль в ядре.
    environment("CARGO_PROFILE_RELEASE_STRIP", "debuginfo")

    val args = mutableListOf("bash", "tools/build-desktop.sh", "--out", outDir.get().asFile.absolutePath)
    if (coreFeatures.isNotBlank()) args += listOf("--features", coreFeatures)
    if (target != null) args += listOf("--target", target)
    if (!bluetooth) args += "--no-bt"
    commandLine(args)

    if (!coreUnpinned) {
        val dir = coreDir
        val tag = coreTag
        val commit = coreCommit
        // Проверка прямо в лямбде, а не функцией скрипта: ссылку на скрипт
        // конфигурационный кэш не сериализует.
        doFirst {
            fun git(vararg args: String): String? {
                val process = ProcessBuilder(listOf("git", "-C", dir.absolutePath) + args)
                    .redirectErrorStream(true).start()
                val out = process.inputStream.bufferedReader().readText().trim()
                return if (process.waitFor() == 0) out else null
            }
            val how = "Завести копию на теге: tools/pin-core.sh $tag. Собрать с другим ядром нарочно: " +
                "-Pratatosk.core.dir=<каталог> -Pratatosk.core.unpinned=true"
            val head = git("rev-parse", "HEAD")
                ?: throw GradleException("Нет ядра в $dir (или это не git-клон). $how")
            if (head != commit) {
                throw GradleException(
                    "Ядро в $dir стоит на ${head.take(12)}, а клиент закреплён на $tag (${commit.take(12)}). $how"
                )
            }
            // Правки в отслеживаемых файлах — это уже не тот выпуск.
            // Неотслеживаемое (target/, заметки редактора) не в счёт.
            val dirty = git("status", "--porcelain", "--untracked-files=no").orEmpty()
            if (dirty.isNotEmpty()) {
                throw GradleException("В ядре $dir есть правки поверх $tag:\n$dirty\n$how")
            }
        }
    }
    inputs.property("coreCommit", if (coreUnpinned) "unpinned" else coreCommit)

    inputs.dir(coreDir.resolve("crates")).withPropertyName("crates")
    inputs.file(coreDir.resolve("Cargo.toml")).withPropertyName("cargoToml")
    inputs.file(coreDir.resolve("Cargo.lock")).withPropertyName("cargoLock")
    inputs.file(coreDir.resolve("tools/build-desktop.sh")).withPropertyName("script")
    inputs.property("features", coreFeatures)
    inputs.property("bluetooth", bluetooth)
    outputs.dir(outDir)
}

val uniffiDir = layout.buildDirectory.dir("generated/uniffi")
val buildRustCore = tasks.register<Exec>("buildRustCore") {
    description = "Собирает ratatosk-ffi под хост и генерирует биндинги Kotlin."
    configureCoreBuild(uniffiDir, target = null)
}

// Windows-библиотека кросс-сборкой (x86_64-pc-windows-gnu). Не по умолчанию:
// нужен mingw-линкер. Подключается к ресурсам с -Pratatosk.windows=true;
// её биндинги не используются — берутся хостовые, признаки те же.
val uniffiWindowsDir = layout.buildDirectory.dir("generated/uniffi-windows")
val buildRustCoreWindows = tasks.register<Exec>("buildRustCoreWindows") {
    description = "Кросс-сборка ratatosk-ffi под Windows x86_64."
    configureCoreBuild(uniffiWindowsDir, target = "x86_64-pc-windows-gnu")
}
val includeWindows = providers.gradleProperty("ratatosk.windows").map { it.toBoolean() }.getOrElse(false)

// Linux arm64 (PinePhone с Mobian, одноплатники). Как и Windows — не по
// умолчанию: нужен линкер `aarch64-linux-gnu-gcc` и цель Rust
// `aarch64-unknown-linux-gnu`. Подключается к ресурсам с -Pratatosk.arm64=true.
//
// Сам `.deb` под arm64 так не получить: `jpackage` кладёт в пакет ту JVM,
// под которой работает, и собирать его надо на arm64. Зато с этой библиотекой
// (и графикой arm64, см. ниже) собирается один jar, который запускается
// системной JVM и там, и здесь.
val uniffiArm64Dir = layout.buildDirectory.dir("generated/uniffi-linux-arm64")
// Эфир в кросс-сборке по умолчанию выключен: `bluer` тянет `libdbus-sys`,
// а тому нужны заголовки dbus **целевой** архитектуры. Их ставят отдельно
// (`dpkg --add-architecture arm64`, `libdbus-1-dev:arm64`, кросс-pkg-config),
// и тогда — `-Pratatosk.arm64.bt=true`.
val arm64Bluetooth = providers.gradleProperty("ratatosk.arm64.bt").map { it.toBoolean() }.getOrElse(false)
val buildRustCoreArm64 = tasks.register<Exec>("buildRustCoreArm64") {
    description = "Кросс-сборка ratatosk-ffi под Linux arm64 (glibc)."
    configureCoreBuild(uniffiArm64Dir, target = "aarch64-unknown-linux-gnu", bluetooth = arm64Bluetooth)
    // Без этого Rust линкует целевые объекты хозяйским `cc`, и `rust-lld`
    // отвечает «incompatible with elf64-x86-64» — по сообщению не догадаться.
    environment("CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_LINKER", "aarch64-linux-gnu-gcc")
    environment("CC_aarch64_unknown_linux_gnu", "aarch64-linux-gnu-gcc")
    doFirst {
        // Иначе падает `cc-rs` на середине сборки `ring`, и по сообщению
        // непонятно, что делать. Говорим прямо и заранее.
        val linker = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .any { File(it, "aarch64-linux-gnu-gcc").canExecute() }
        require(linker) {
            "Нет линкера aarch64-linux-gnu-gcc. Установите его " +
                "(Debian/Ubuntu: sudo apt install gcc-aarch64-linux-gnu) и цель Rust: " +
                "rustup target add aarch64-unknown-linux-gnu"
        }
    }
}
val includeArm64 = providers.gradleProperty("ratatosk.arm64").map { it.toBoolean() }.getOrElse(false)

// Имя jar-а Compose берёт по машине сборки («linux-x64»), а внутри лежат обе
// архитектуры — скажем это в имени, иначе на PinePhone файл выглядит чужим.
if (includeArm64) {
    tasks.matching { it.name == "packageUberJarForCurrentOS" }.configureEach {
        // Тип задачи — `org.gradle.jvm.tasks.Jar`, а не `bundling.Jar`.
        (this as org.gradle.jvm.tasks.Jar).archiveFileName.set("Ratatosk-linux-x64-arm64-$appVersion.jar")
    }
}

// postmarketOS: PinePhone и другие телефоны на Alpine. Alpine — это musl,
// а не glibc, и библиотека под aarch64-unknown-linux-gnu там не грузится:
// ей нужен ld-linux-aarch64.so.1, которого в musl нет. Цель поэтому —
// aarch64-unknown-linux-musl, а линкер — zig через cargo-zigbuild
// (tools/pmos/zig-cc.sh): готового кросс-gcc под musl ни в Fedora, ни
// в Debian нет, а zig несёт musl для всех архитектур в себе.
//
// `-crt-static`: musl-цели Rust по умолчанию линкуют libc статически, а
// динамическая библиотека с такой libc не собирается. Ради .so libc должна
// быть системной — /lib/ld-musl-aarch64.so.1.
//
// Эфир (bt) здесь есть, в отличие от glibc-варианта: `bluer` тянет
// libdbus-sys, тому нужны заголовки и библиотека dbus **целевой** системы,
// и для Alpine их можно взять из её же пакетов — tools/pmos/dbus-sysroot.sh
// складывает их в отдельный sysroot, а pkg-config получает кросс-настройки
// ниже. Для Debian-arm64 такого скрипта нет, и там эфир по-прежнему
// отдельной просьбой.
//
// Подключается с -Pratatosk.pmos=true и вместе с -Pratatosk.arm64=true не
// живёт: обе кладут библиотеку в один каталог JNA, linux-aarch64, — JNA
// glibc от musl не отличает.
val uniffiMuslDir = layout.buildDirectory.dir("generated/uniffi-linux-arm64-musl")
val pmosSysrootDir = layout.buildDirectory.dir("pmos-sysroot")
val pmosSysroot = tasks.register<Exec>("pmosSysroot") {
    description = "Складывает sysroot с dbus под aarch64/musl из пакетов Alpine (для эфира)."
    group = "ratatosk"
    val script = rootDir.resolve("tools/pmos/dbus-sysroot.sh")
    inputs.file(script)
    outputs.dir(pmosSysrootDir)
    commandLine("bash", script.absolutePath, pmosSysrootDir.get().asFile.absolutePath)
}
val buildRustCoreMusl = tasks.register<Exec>("buildRustCoreMusl") {
    description = "Кросс-сборка ratatosk-ffi под Linux arm64 с musl (postmarketOS)."
    configureCoreBuild(uniffiMuslDir, target = "aarch64-unknown-linux-musl")
    dependsOn(pmosSysroot)
    inputs.dir(pmosSysrootDir)
    // pkg-config при кросс-сборке отказывается отвечать, пока ему не скажут,
    // что это нарочно, — и ищет только там, куда указали суффиксом цели.
    val sysroot = pmosSysrootDir.get().asFile.absolutePath
    environment("PKG_CONFIG_ALLOW_CROSS", "1")
    environment("PKG_CONFIG_SYSROOT_DIR_aarch64_unknown_linux_musl", sysroot)
    environment("PKG_CONFIG_LIBDIR_aarch64_unknown_linux_musl", "$sysroot/usr/lib/pkgconfig")
    environment("PKG_CONFIG_PATH_aarch64_unknown_linux_musl", "$sysroot/usr/lib/pkgconfig")
    val zigCc = rootDir.resolve("tools/pmos/zig-cc.sh").absolutePath
    environment("CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_LINKER", zigCc)
    environment("CC_aarch64_unknown_linux_musl", zigCc)
    environment("AR_aarch64_unknown_linux_musl", rootDir.resolve("tools/pmos/zig-ar.sh").absolutePath)
    environment("CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_RUSTFLAGS", "-C target-feature=-crt-static")
    // Отладочные символы здесь снимаются не линкером, а после. Снимать их
    // линкером значит передать zig `--strip-debug`, а zig понимает его как
    // «снять всё», вместе с таблицей символов, — и генератор привязок в
    // скрипте ядра не находит в библиотеке метаданных UniFFI. Поэтому
    // библиотека собирается целиком (с отладкой она вдвое больше), а
    // отладка снимается eu-strip-ом: тот, в отличие от strip из binutils,
    // читает ELF любой архитектуры.
    environment("CARGO_PROFILE_RELEASE_STRIP", "none")
    val lib = uniffiMuslDir.map { it.file("resources/linux-aarch64/libratatosk_ffi.so") }
    doFirst {
        val path = System.getenv("PATH").orEmpty().split(File.pathSeparator)
        fun has(tool: String) = path.any { File(it, tool).canExecute() }
        require(has("cargo-zigbuild")) {
            "Нет cargo-zigbuild. Установите его и zig: cargo install cargo-zigbuild; " +
                "sudo dnf install zig (или pip install ziglang) — и цель Rust: " +
                "rustup target add aarch64-unknown-linux-musl"
        }
        require(has("eu-strip")) { "Нет eu-strip (пакет elfutils): sudo dnf install elfutils" }
        require(has("pkg-config")) { "Нет pkg-config: без него libdbus-sys не найдёт dbus в sysroot" }
    }
    doLast {
        val file = lib.get().asFile
        val strip = ProcessBuilder("eu-strip", "-g", file.absolutePath).inheritIO().start().waitFor()
        check(strip == 0) { "eu-strip вернул $strip для $file" }
    }
}
val includePmos = providers.gradleProperty("ratatosk.pmos").map { it.toBoolean() }.getOrElse(false)
require(!(includePmos && includeArm64)) {
    "-Pratatosk.pmos и -Pratatosk.arm64 вместе не собираются: обе библиотеки легли бы в linux-aarch64"
}
if (includePmos) {
    tasks.matching { it.name == "packageUberJarForCurrentOS" }.configureEach {
        (this as org.gradle.jvm.tasks.Jar).archiveFileName.set("Ratatosk-linux-arm64-musl-$appVersion.jar")
    }
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir(files(uniffiDir.map { it.dir("kotlin") }).builtBy(buildRustCore))
}
sourceSets.named("main") {
    resources.srcDir(files(uniffiDir.map { it.dir("resources") }).builtBy(buildRustCore))
    if (includeWindows) {
        resources.srcDir(files(uniffiWindowsDir.map { it.dir("resources") }).builtBy(buildRustCoreWindows))
    }
    if (includeArm64) {
        resources.srcDir(files(uniffiArm64Dir.map { it.dir("resources") }).builtBy(buildRustCoreArm64))
    }
    if (includePmos) {
        resources.srcDir(files(uniffiMuslDir.map { it.dir("resources") }).builtBy(buildRustCoreMusl))
    }
}

// Версия Skiko — та, что тянет Compose Multiplatform из каталога версий;
// при обновлении Compose сверить: ./gradlew :app:dependencies | grep skiko
val skikoVersion = "0.150.1"

dependencies {
    implementation(compose.desktop.currentOs)
    // Графика Skia под arm64 — только когда её просят: это ещё десятки мегабайт
    // в сборке, а хозяйской машине она не нужна.
    if (includeArm64) {
        implementation("org.jetbrains.skiko:skiko-awt-runtime-linux-arm64:$skikoVersion")
    }
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material3.adaptive)
    implementation(libs.compose.material3.adaptive.layout)
    implementation(libs.compose.material3.adaptive.navigation)
    implementation(libs.compose.material3.adaptive.navigation.suite)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.components.resources)

    implementation(libs.jna)
    implementation(libs.jna.platform)
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.swing)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.datastore.preferences)
    implementation(libs.coil.compose)
    implementation(libs.coil.network)
    implementation(libs.commonmark)
    implementation(libs.commonmark.autolink)
    implementation(libs.commonmark.strikethrough)
    implementation(libs.commonmark.tables)
    implementation(libs.qrcode)

    testImplementation(libs.junit)
}

compose.desktop {
    application {
        mainClass = "chat.ratatosk.desktop.MainKt"
        // JBR из Android Studio (частый JAVA_HOME) идёт без jpackage — берём
        // тот же JDK, которым компилируем.
        javaHome = javaToolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(17)
        }.get().metadata.installationPath.asFile.absolutePath
        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            // По :app:suggestRuntimeModules; jdk.unsupported нужен JNA и DataStore.
            modules("java.instrument", "jdk.unsupported")
            packageName = "Ratatosk"
            packageVersion = appVersion
            description = "Ratatosk — переписка без серверов"
            vendor = "Ratatosk"

            linux {
                // Без него `packageDeb` подставляет адрес сборочной машины.
                debMaintainer = "noreply@ratatosk.chat"
                appCategory = "Network"
                shortcut = true
                iconFile.set(project.file("src/main/resources/icon.png"))
            }

            windows {
                // Один и тот же UUID на все выпуски: по нему установщик
                // понимает, что это обновление, а не второе приложение.
                // Меняется только если это уже другое приложение.
                upgradeUuid = "2f4c9c1e-8f1a-4f2a-9b3e-5a7c6d0e1b42"
                menuGroup = "Ratatosk"
                menu = true
                shortcut = true
                iconFile.set(project.file("src/main/resources/icon.ico"))
            }

            macOS {
                bundleID = "chat.ratatosk.desktop"
                iconFile.set(project.file("src/main/resources/icon.png"))
            }
        }
    }
}

// --- Пакет для postmarketOS ------------------------------------------------
//
// Сам .apk здесь не собирается: его делает abuild на телефоне (или
// pmbootstrap), и это по-алпийски правильно — пакет подписывается ключом
// того, кто его ставит. Здесь складывается всё, что abuild-у нужно: jar,
// Skiko под arm64 из Maven, прокладка, обёртка, ярлык и APKBUILD с
// вписанными версией и контрольными суммами. Дальше — README, «PinePhone».
val skikoArm64 = files(
    configurations.detachedConfiguration(
        dependencies.create("org.jetbrains.skiko:skiko-awt-runtime-linux-arm64:$skikoVersion"),
    ).apply { isTransitive = false },
)

tasks.register("packagePmos") {
    description = "Складывает каталог для abuild: jar, Skiko arm64, прокладка, APKBUILD (postmarketOS)."
    group = "ratatosk"
    val jarName = "Ratatosk-linux-arm64-musl-$appVersion.jar"
    val jar = layout.buildDirectory.file("compose/jars/$jarName")
    val template = rootDir.resolve("tools/pmos/APKBUILD.in")
    val extras = listOf("ratatosk", "ratatosk.desktop", "skiko-musl-shim.c", "50_ratatosk.nft").map { rootDir.resolve("tools/pmos/$it") }
    val icon = projectDir.resolve("src/main/resources/icon.png")
    val out = layout.buildDirectory.dir("pmos")
    val version = appVersion
    val skiko = skikoVersion
    // В локальные значения, а не к полям скрипта: лямбда doLast, поймавшая
    // поле, тащит за собой весь объект скрипта, а его кэш конфигурации
    // хранить не умеет.
    val skikoFiles = skikoArm64
    if (includePmos) {
        dependsOn("packageUberJarForCurrentOS")
    } else {
        doFirst { throw GradleException("packagePmos нужен -Pratatosk.pmos=true: без него jar собирается без ядра под musl") }
    }
    inputs.file(jar)
    inputs.file(template)
    inputs.files(extras)
    inputs.file(icon)
    inputs.files(skikoFiles)
    inputs.property("version", version)
    inputs.property("skiko", skiko)
    outputs.dir(out)
    doLast {
        val dir = out.get().asFile
        dir.deleteRecursively()
        dir.mkdirs()
        val skikoJar = skikoFiles.singleFile
        val sources = linkedMapOf(
            jarName to jar.get().asFile,
            "skiko-awt-runtime-linux-arm64-$skiko.jar" to skikoJar,
        )
        extras.forEach { sources[it.name] = it }
        sources["icon.png"] = icon
        val sums = StringBuilder()
        for ((name, src) in sources) {
            val dst = File(dir, name)
            src.copyTo(dst, overwrite = true)
            if (name == "ratatosk") dst.setExecutable(true)
            val digest = MessageDigest.getInstance("SHA-512").digest(dst.readBytes())
            sums.append(digest.joinToString("") { b -> "%02x".format(b) }).append("  ").append(name).append('\n')
        }
        File(dir, "APKBUILD").writeText(
            template.readText()
                .replace("@VERSION@", version)
                .replace("@SKIKO@", skiko)
                .replace("@SHA512SUMS@", sums.toString().trimEnd()),
        )
        println("готово: $dir — скопируйте каталог на телефон и соберите пакет abuild-ом (README, «PinePhone»)")
    }
}

// --- Зависимости .deb -----------------------------------------------------
//
// `ffmpeg` — им играются и пишутся голосовые и проигрываются кружки:
// своего декодера Opus на JVM нет, а нативные библиотеки ради этого —
// сотня мегабайт. Без него приложение работает, но запись и просмотр
// молча не работали бы, и человек винил бы приложение, а не
// отсутствующий пакет.
//
// Остальное — то, что линкует **сама библиотека ядра**: эфир (BlueZ)
// на Linux собирается всегда, отсюда dbus, а за ним systemd и libcap.
// Их приходится называть руками: jpackage осматривает JVM и приложение,
// а нашу библиотеку грузит JNA из ресурсов, и в его список она не
// попадает. Не назвав, получаем UnsatisfiedLinkError при запуске —
// и ни слова о том, чего не хватает.
//
// Плагин Compose своей строчки для `Depends` не даёт, зато пробрасывает
// в jpackage свободные доводы — ими и говорим.
tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
    if (name.contains("Deb", ignoreCase = true)) {
        freeArgs.addAll(
            "--linux-package-deps",
            // Без пробелов: jpackage читает доводы из файла и делит их
            // по пробелам, так что «ffmpeg, libdbus-1-3» превращается
            // в неизвестный ключ. Запятая без пробела для dpkg законна.
            "ffmpeg,libdbus-1-3,libsystemd0,libcap2",
        )
    }
}

// --- Переносимость .deb между Debian и Ubuntu -----------------------------
//
// Зависимости пакету выписывает jpackage — по библиотекам **машины
// сборки**. В Ubuntu 24.04 половина из них переименована переходом на
// 64-битный time_t (`libasound2` → `libasound2t64`), в Debian 12 имена
// прежние, и пакет, собранный на одной системе, на другой не ставится
// вовсе. Скрипт дописывает в control список через `|`: существует из
// пары одно, и его достаточно.
val portableDeb = tasks.register<Exec>("portableDeb") {
    description = "Делает зависимости .deb переносимыми между Debian и Ubuntu."
    group = "ratatosk"
    val binaries = layout.buildDirectory.dir("compose/binaries")
    commandLine("bash", rootDir.resolve("tools/portable-deb.sh").absolutePath, binaries.get().asFile.absolutePath)
    onlyIf { binaries.get().asFile.isDirectory }
}

tasks.matching { it.name == "packageDeb" || it.name == "packageReleaseDeb" }.configureEach {
    finalizedBy(portableDeb)
}

tasks.withType<Test>().configureEach {
    providers.gradleProperty("ratatosk.test.keyring").orNull?.let { systemProperty("ratatosk.test.keyring", it) }

    // Язык проверок закреплён, и это не прихоть. `Strings` выбирает слова
    // по языку системы, а часть проверяемой логики живёт **только**
    // в русской ветке — склонения «вложение/вложения/вложений». Пока язык
    // брался у машины, набор проверок был зелёным здесь и красным в CI,
    // причём про слова, а не про поведение: худший вид падения — тот,
    // который зависит от того, кто запускает.
    //
    // Через jvmArgs, а не systemProperty: `Locale.getDefault()` читается
    // при запуске JVM, и свойство, поставленное позже, на него не влияет.
    jvmArgs("-Duser.language=ru", "-Duser.country=RU")
}
