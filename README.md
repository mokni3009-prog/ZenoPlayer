# Zeno Player

Lecteur vidéo Android — ExoPlayer + VLC, stabilité du direct, m3u / m3u8 / Stalker, sous-titres, chapitres, Chromecast, LAN, autotest.

- **Package :** `com.zenoplayer.app`
- **Version :** 1.0.0 (versionCode 1)
- **Langue de l'interface :** français
- **Moteurs :** ExoPlayer (par défaut) + libVLC (secours)
- **APK :** universel (arm64-v8a + armeabi-v7a)

## Build

Le build se fait sur GitHub Actions (`.github/workflows/build-apk.yml`) :
chaque push sur `main` construit l'APK release signé et publie une
release GitHub avec l'APK universel.

Le keystore de signature n'est **jamais** commité : il est fourni par
le secret GitHub `RELEASE_KEYSTORE_BASE64` (avec
`RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`,
`RELEASE_KEY_PASSWORD`).

## Fonctionnalités (v1.0.0)

- Double moteur ExoPlayer + VLC, un seul actif à la fois, bascule automatique
- Stabilité du direct : reconnexion silencieuse, récupération en 3 couches, watchdog, profils de buffer par réseau
- Sources : vidéos de l'appareil, m3u (URL / fichier local), m3u8 (HLS), portail Stalker (MAC) — contenu séparé en Chaînes / Films / Séries
- EPG, zapping, chaîne précédente
- Sous-titres SRT/ASS/VTT + téléchargement (OpenSubtitles, clé API en option)
- Chapitres, vitesse 0,25–4×, égaliseur 10 bandes, volume jusqu'à 200 %, mode nuit
- Gestes MX, Chromecast, LAN (SMB/FTP/WebDAV/UPnP), bibliothèque avec affiches (TMDb)
- Reprise, favoris, historique, saut auto intro/générique, épisode suivant auto
- PiP + lecture en arrière-plan, minuteur d'arrêt, verrouillage enfant
- Rapports d'erreurs + autotest, mise à jour dans l'application
- Écran de démarrage (1,5 s) : logo, nom, trois promesses
