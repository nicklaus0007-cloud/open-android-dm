# Intégration Android complète — Open Android DM

Le moteur Rust `opendm-core` délègue les fonctionnalités natives Android (YouTube/FFmpeg, navigateur sniffer, lecteur Media3, service de premier plan, coffre chiffré AES-256-GCM) au pont Kotlin local (`127.0.0.1:45679`).

## Confidentialité & Sécurité des données
- **Zéro télémétrie, zéro tracker, zéro collecte** : aucune donnée utilisateur n'est envoyée à un serveur tiers.
- **Permissions strictement minimales** dans `android-bridge/AndroidManifest.xml` :
  - Aucune géolocalisation (`ACCESS_FINE_LOCATION` / `COARSE_LOCATION` supprimées avec `tools:node="remove"` + désactivée dans WebView).
  - Aucun accès caméra, micro, contacts, SMS ou journaux d'appels.
  - Stockage Carte SD via **Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`)**.

## Étapes après `npx tauri android init`

1. Copier tous les fichiers `.kt` de `android-bridge/` dans :
   `src-tauri/gen/android/app/src/main/java/org/opendm/app/`
2. Fusionner `android-bridge/AndroidManifest.xml` avec celui de `src-tauri/gen/android/app/src/main/AndroidManifest.xml`.
3. Ajouter JitPack dans `settings.gradle.kts` :
   ```kotlin
   maven { url = uri("https://jitpack.io") }
   ```
4. Ajouter les dépendances dans `src-tauri/gen/android/app/build.gradle.kts` :
   ```kotlin
   dependencies {
       implementation("io.github.junkfood02.youtubedl-android:library:0.17.2")
       implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.2")
       implementation("androidx.media3:media3-exoplayer:1.4.1")
       implementation("androidx.media3:media3-ui:1.4.1")
       implementation("androidx.biometric:biometric:1.1.0")
   }
   ```
5. Dans `MainActivity.kt` :
   ```kotlin
   override fun onCreate(savedInstanceState: Bundle?) {
       super.onCreate(savedInstanceState)
       OpenDmMediaBridge.start(this)
       OpenDmMediaBridge.handleShareIntent(intent)
   }
   override fun onNewIntent(intent: Intent) {
       super.onNewIntent(intent)
       OpenDmMediaBridge.handleShareIntent(intent)
   }
   ```
6. Compiler l'APK :
   ```bash
   npx tauri android build --apk
   ```
