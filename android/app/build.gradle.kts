plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.vipemee.hopmap"
    compileSdk = 37 // requis par mls-android (ADR 15) ; targetSdk reste 34

    defaultConfig {
        applicationId = "io.github.vipemee.hopmap"
        minSdk = 26 // requis par mls-android (MLS, ADR 15)
        targetSdk = 34
        versionCode = 25
        versionName = "0.1.0-beta26-dev26"
        // Ship only arm64 (virtually all phones since 2019): the 4-ABI build was ~58 MB
        // because of 4 copies of libmaplibre.so — huge APK = slow cold start = ANR when an
        // alarm wakes a dead process.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        // Local testing: sign release with the standard local debug keystore (well-known
        // default credentials, not a secret) so release test builds are signature-compatible
        // with debug installs. Real releases must use a dedicated key (never committed).
        create("release") {
            // Dedicated release key, NEVER committed: read from ~/.gradle/gradle.properties or
            // environment variables (CI secrets). Without it, release builds fall back to the
            // local debug key (test builds only — never publish those).
            fun secret(name: String): String? =
                (project.findProperty(name) as String?) ?: System.getenv(name)
            val releaseStore = secret("HOPMAP_RELEASE_STORE_FILE")?.let { File(it) }
            val ks = File(System.getProperty("user.home"), ".android/debug.keystore")
            if (releaseStore != null && !releaseStore.exists()) {
                // A release key was configured but the file is gone: never fall back silently
                // to the debug key (that would ship a release signed with a public key).
                throw GradleException("HOPMAP_RELEASE_STORE_FILE points to a missing file: $releaseStore")
            }
            if (releaseStore != null) {
                storeFile = releaseStore
                storePassword = secret("HOPMAP_RELEASE_STORE_PASSWORD")
                keyAlias = secret("HOPMAP_RELEASE_KEY_ALIAS")
                keyPassword = secret("HOPMAP_RELEASE_KEY_PASSWORD")
            } else if (ks.exists()) {
                storeFile = ks
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            // Signature de release à configurer (clé dédiée, jamais commitée).
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        // mls-kmp 1.3.0 est compilé avec Kotlin 2.4 (metadata > 2.0) : on ignore le check de
        // version des métadonnées (les classes restent compatibles à l'usage).
        freeCompilerArgs += "-Xskip-metadata-version-check"
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // Stockage chiffré des secrets (JWT, état MLS) : MasterKey AES-256-GCM dans l'Android Keystore.
    // Repris de ShareMyLoc (SecureStore).
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // HTTP : PROPFIND/MKCOL (vérification du mot de passe d'app Murena) refusés par
    // HttpURLConnection -> OkHttp. TLS = autorités système, aucun TrustManager custom.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Carte FOSS : MapLibre Native + tuiles OSM (assets/osm-style.json, URL configurable, cache local).
    implementation("org.maplibre.gl:android-sdk:11.13.5")

    // Coroutines (service foreground + synchro arrière-plan via AlarmManager, framework).
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Location: NO Google Play Services (proprietary, blocks F-Droid, contradicts the no-Google
    // goal). The platform LocationManager is used directly (AOSP fused provider when present,
    // GPS + network otherwise) — see location/LocationProvider.kt.

    // Chiffrement de bout en bout : MLS (RFC 9420) via mls-kmp (vitorpamplona.mls:mls),
    // implémentation 100 % Kotlin (stdlib + crypto-kmp), interop testée avec OpenMLS et ts-mls.
    // Moteur branché dans MlsEngines.engine (voir mls/MlsKmpEngine.kt).
    implementation("com.vitorpamplona.mls:mls:1.3.0")
    // QR scanning for the desktop-pairing deep link (FOSS, no Google services).
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // Push : PAS de push en MVP (backend Murena Workspace, ADR 14) -> polling WebDAV 30-60 s
    // au premier plan + alarme AlarmManager ~15 min en arrière-plan (setAndAllowWhileIdle).
    // TODO(V2): connecteur UnifiedPush (android-connector) avec le serveur dédié (ntfy).

    // Tests unitaires JVM (round-trip MLS de MlsKmpEngine).
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
