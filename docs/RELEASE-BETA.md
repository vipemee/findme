# Processus de release bêta (Android)

Ce document décrit la procédure exacte pour publier une **version bêta** de FindMe,
destinée aux testeurs (ex. : deuxième téléphone du développeur) via **GitHub Releases
+ Obtainium**. La version de production (Google Play, F-Droid) n'est pas concernée ici.

## Principes

- Le canal bêta = une **pre-release GitHub** (tag `v0.1.0-betaN`) avec l'APK attaché en asset.
- Les testeurs installent / mettent à jour via **Obtainium** (app FOSS qui surveille les
  releases GitHub), ou en téléchargeant l'APK à la main.
- Aucune APK n'est versionnée dans git : seul le tag est poussé, l'APK est uploadé sur la release.

## Prérequis build (poste du développeur)

- JDK 17 (`JAVA_HOME=C:/dev/java/jdk17`), Android SDK (`ANDROID_HOME=C:/android_sdk`,
  plateformes `android-37` + build-tools installés).
- `android/local.properties` contient `sdk.dir=C:/android_sdk` (fichier gitignoré).
- Le script `gradlew` de ce dépôt n'initialise pas `APP_HOME` : lancer gradle avec
  `APP_HOME` positionné explicitement.

```bash
cd android
set APP_HOME=%CD%
set JAVA_HOME=C:\dev\java\jdk17
gradlew.bat assembleDebug
# APK : app\build\outputs\apk\debug\app-debug.apk
```

## Procédure de release bêta

1. **Versionner** : dans `android/app/build.gradle.kts`, incrémenter `versionCode`
   (obligatoire à chaque bêta, sinon Android refuse la mise à jour) et passer
   `versionName` à `0.1.0-betaN`.
2. **Compiler** : `assembleDebug` → copier l'APK dans `android/.apkbuild/` (gitignoré) :
   `findme-0.1.0-betaN.apk`.
3. **Commiter** : `git add -A && git commit -m "..."`.
4. **Taguer** : `git tag -a v0.1.0-betaN -m "Bêta 0.1.0-betaN"`.
5. **Pousser** : `git push origin main && git push origin v0.1.0-betaN`.
6. **Créer la pre-release GitHub** : github.com/vipemee/findme → Releases →
   « Draft a new release » → choisir le tag → cocher **« Set as a pre-release »** →
   joindre l'APK en asset → publier.
   (Obtainium ne voit que les releases avec un asset APK ; un tag nu ne suffit pas.)

## Installation côté testeur (Android)

Voir le guide pas à pas dans le [README.md](../README.md) (« Version bêta »).

## ⚠️ Points d'attention

- **Signature** : toutes les APK bêta doivent être signées avec la même clé (ici la clé
  debug `~/.android/debug.keystore`). Une bêta sideloadée et une future appli installée
  depuis le Play Store auront des signatures différentes : elles ne peuvent pas coexister
  sur le même téléphone (désinstaller l'une avant l'autre).
- **versionCode croissant** obligatoire à chaque bêta.
- Une bêta n'est **pas** publiée sur le Play Store : le canal production reste vide tant
  que la version n'est pas stable. Pour le Play (plus tard) : `targetSdk` ≥ 36,
  signingConfig release (keystore upload, jamais commité), privacy policy, formulaire
  Data Safety (localisation partagée, chiffrée E2E), justification de la localisation
  en arrière-plan.
- **F-Droid** (version stable uniquement) : licence AGPLv3 OK, aucune dépendance Google ;
  soumission via MR sur `gitlab.com/fdroid/fdroiddata` (métadonnées
  `metadata/org.findme.app.yml`).
