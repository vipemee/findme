plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.findme.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.findme.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            // Signature de release à configurer (clé dédiée, jamais commitée).
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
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

    // Coroutines + WorkManager (envoi batché des positions, contrainte réseau).
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // Chiffrement de bout en bout : MLS (RFC 9420) via OpenMLS (bindings Kotlin/UniFFI).
    // TODO(MVP): ajouter la dépendance OpenMLS/UniFFI et MLS-TS n'est PAS embarqué côté Android.

    // Push : PAS de push en MVP (backend Murena Workspace, ADR 14) -> polling WebDAV 30-60 s
    // au premier plan + WorkManager en arrière-plan + geofencing local.
    // TODO(V2): connecteur UnifiedPush (android-connector) avec le serveur dédié (ntfy).
}
