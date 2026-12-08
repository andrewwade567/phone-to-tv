# Phone to TV — Mi TV Media Hub (Local Phone Storage + Google Photos)

Two native Android apps:

1. **Phone Media Server (`:phone-app`)**
   - 1-Tap **Start Server** button + displays your exact **Wi-Fi IP address**
   - Streams your entire phone storage over local Wi-Fi with HTTP 206 byte-range video streaming

2. **Mi TV Client (`:tv-app`)**
   - **Phone Storage (Direct IP)**: Enter your phone's IP address to browse folders with the built-in **Pro Photo Media Viewer** (Zoom, Rotate, Slideshow, Filmstrip) and **VLC-Style Video Player** (Seek bar, +/-10s, Speed 0.5x–2x, Aspect Ratio, Volume, Loop, Auto-hide HUD).
   - **Google Photos (Sign In)**: Open `photos.google.com` directly inside the Mi TV app with persistent cookies (stays signed in), desktop/TV layout, plus a 1-click **Open in TV Browser** fallback if Google's security policy blocks embedded WebView sign-in on your TV.

## Build Both APKs Automatically on GitHub (No Android Studio Needed)
1. Upload all files from this ZIP to a GitHub repository.
2. Open the **Actions** tab and run **Build PhoneToTV APKs**.
3. Download the **PhoneToTV-APKs** artifact containing `MiTV-MediaViewer.apk` and `Phone-MediaServer.apk`.

## Build Locally in Android Studio
```bash
./gradlew :tv-app:assembleDebug :phone-app:assembleDebug
```
