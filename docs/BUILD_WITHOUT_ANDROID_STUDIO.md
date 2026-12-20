# Building the DRISHTI LITE APK without installing Android Studio

Two routes. **Option A needs nothing but a web browser** and is the one to use
if the Android Studio download keeps failing.

---

## Option A — Build in the cloud with GitHub Actions (browser only)

GitHub runs the build on its own Linux machines, which already have the Android
SDK. You upload the project once, and every build after that is one click. Free.

### A1. Get a GitHub account
If you don't have one: <https://github.com/signup> (free, needs an email).

### A2. Create an empty repository
1. Go to <https://github.com/new>.
2. **Repository name:** `drishti-lite`
3. Choose **Private** (nobody else can see it).
4. Leave "Add a README" unticked.
5. Click **Create repository**.

### A3. Upload the project
1. Unzip `DrishtiLite.zip` on your PC, e.g. to `E:\DRISHTI_LITE\DrishtiLite`.
2. On the new, empty repository page click the link **uploading an existing file**.
3. Open `E:\DRISHTI_LITE\DrishtiLite` in Explorer, press **Ctrl+A** to select
   everything **inside** it, and drag it into the browser window.
   Drag the *contents*, not the outer folder, so that `settings.gradle.kts` ends
   up at the top level of the repository.
4. Wait until all files are listed (about 100 files, ~1 MB), then click
   **Commit changes**.

> **Check:** the repository home page must show `settings.gradle.kts`, `gradlew`,
> `app/` and `.github/`.
>
> If `.github` is missing (some browsers skip folders whose name starts with a
> dot), add it by hand: **Add file → Create new file**, type
> `.github/workflows/build-apk.yml` in the name box, paste the contents of that
> same file from the unzipped folder, then **Commit changes**.

### A4. Wait for the build
Uploading already started it. Open the **Actions** tab and click the run named
*Build APK*. The first build takes roughly **5–12 minutes** (it downloads Gradle
and the NDK); later builds are faster.

### A5. Get the APK onto the phone
When the run finishes with a green tick, either:

- **Direct link (easiest):** go to the repository home page → **Releases** in
  the right sidebar → **DRISHTI LITE - latest build** → `drishti-lite.apk`.
  Open that link in the phone's browser and download it.
  (On a private repository you must be signed in to GitHub on the phone.)
- **Or:** Actions → the finished run → **Artifacts** → `drishti-lite-apk`.
  This downloads as a `.zip`, so unzip it to get the `.apk`.

### A6. Install on the phone
Open the downloaded `.apk`. Android will ask to allow installing unknown apps
for your browser or file manager: allow it, then **Install**.

### A7. If the build fails (red ✗)
Click the failed run → the red step → copy the lines containing `error:` and
paste them to me. The workflow also prints a "Collect failure details" section
with the compiler and CMake errors gathered together.

### Making changes later
Edit any file straight in the GitHub web editor (pencil icon) and commit. Each
commit builds a fresh APK automatically. You can also start a build by hand from
**Actions → Build APK → Run workflow**.

---

## Option B — Command line on your PC, no Android Studio (~500 MB)

Smaller than Android Studio (which is ~1 GB download and ~10 GB installed), and
it builds entirely offline afterwards.

### B1. Install JDK 17
<https://adoptium.net> → **Temurin 17 (LTS)** → Windows x64 `.msi`. Tick
"Set JAVA_HOME" in the installer.

### B2. Install the Android command line tools
1. Go to <https://developer.android.com/studio> and scroll to the bottom:
   **Command line tools only** → `commandlinetools-win-*.zip` (~150 MB).
2. Unzip so that you get this exact layout:
   ```
   E:\Android\Sdk\cmdline-tools\latest\bin\sdkmanager.bat
   ```
   (the zip contains a `cmdline-tools` folder — rename its inner folder to `latest`).

### B3. Install the SDK pieces
Open **Command Prompt**:
```bat
setx ANDROID_HOME E:\Android\Sdk
set ANDROID_HOME=E:\Android\Sdk
cd /d %ANDROID_HOME%\cmdline-tools\latest\bin
sdkmanager.bat --licenses
sdkmanager.bat "platform-tools" "platforms;android-35" "build-tools;35.0.0" "ndk;27.0.12077973" "cmake;3.22.1"
```
Answer `y` to the licence prompts. This downloads about 2 GB.

### B4. Build
```bat
cd /d E:\DRISHTI_LITE\DrishtiLite
gradlew.bat assembleDebug
```
First run downloads Gradle 8.11.1 and the Android Gradle plugin (~300 MB).

The APK appears at:
```
E:\DRISHTI_LITE\DrishtiLite\app\build\outputs\apk\debug\app-debug.apk
```

### B5. Install on the phone
Copy the APK to the phone (cable, Google Drive, WhatsApp to yourself) and open it.
Or, with the phone connected by USB and USB debugging on:
```bat
%ANDROID_HOME%\platform-tools\adb.exe install -r app\build\outputs\apk\debug\app-debug.apk
```

---

## If the Android Studio download itself keeps failing

- On <https://developer.android.com/studio>, use the **.zip** download instead of
  the `.exe` installer: no installer, and it can be resumed.
- Some office, campus and institutional networks block `dl.google.com`. Try a
  mobile hotspot.
- Use a download manager so a dropped connection resumes instead of restarting.
- You do not need Android Studio at all for Option A.
