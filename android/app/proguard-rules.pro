# PC IoT Remote v3.2.0 — R8 code minification + resource shrinking for release builds.
#
# Verification of SDK consumer rules (shipped inside the AAR/jar and applied by R8
# automatically on top of this file):
#   * androidx.camera: camera-core AAR ships proguard.txt (`-keep,allowshrinking class **
#     extends androidx.camera.core.impl.Quirk` etc.).
#   * okhttp3: okhttp jar ships META-INF/proguard/okhttp3.pro (PublicSuffixDatabase,
#     -dontwarn for Conscrypt/BouncyCastle/OpenJSSE/platform).
#   * androidx.compose.runtime: runtime AAR ships proguard.txt (Composer/ComposerImpl
#     {@code assumenosideeffects}).
#   * com.google.mlkit:genai-prompt / barcode-scanning ship their own consumer rules too.
# The explicit rules below cover what those consumer files do not: full keeps for the
# ML Kit GenAI / Barcode reflection surfaces, targeted keeps for the CameraX / OkHttp /
# Compose APIs our code calls, org.json, and the app's own JSON data/model classes.

# --- Reflection metadata ---
-keepattributes *Annotation*, InnerClasses, EnclosingMethod, Signature, Exceptions
-keep class kotlin.Metadata { *; }
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }

# --- ML Kit GenAI (on-device Gemini Nano / AICore) ---
-keep class com.google.mlkit.genai.** { *; }
-dontwarn com.google.mlkit.genai.**

# --- ML Kit Barcode Scanning (bundled model: camera stream + gallery photo QR) ---
-keep class com.google.mlkit.vision.barcode.** { *; }
-keep class com.google.mlkit.vision.common.** { *; }
# v3.2.0 photo QR: InputImage.fromFilePath(context, uri) + BarcodeScanning.getClient(options).process(image)
-keep class com.google.mlkit.vision.common.InputImage { *; }
-keep class com.google.mlkit.vision.barcode.BarcodeScanning { *; }
-keep class com.google.mlkit.vision.barcode.BarcodeScannerOptions { *; }
-keep class com.google.mlkit.vision.barcode.BarcodeScannerOptions$Builder { *; }
-keep class com.google.mlkit.common.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_barcode.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_common.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# --- CameraX (QR scanner; consumer proguard.txt keeps Quirk subclasses) ---
-keep class androidx.camera.lifecycle.ProcessCameraProvider { *; }
-keep class androidx.camera.core.CameraSelector { *; }
-keep class androidx.camera.core.Preview { *; }
-keep class androidx.camera.core.ImageAnalysis { *; }
-keep class androidx.camera.core.ImageAnalysis$Analyzer { *; }
-keep class androidx.camera.core.ImageProxy { *; }
-dontwarn androidx.camera.**

# --- OkHttp / Okio (consumer META-INF/proguard/okhttp3.pro covers internals) ---
-keep class okhttp3.OkHttpClient { *; }
-keep class okhttp3.OkHttpClient$Builder { *; }
-keep class okhttp3.Request { *; }
-keep class okhttp3.Request$Builder { *; }
-keep class okhttp3.Response { *; }
-keep class okhttp3.WebSocket { *; }
-keep class okhttp3.WebSocketListener { *; }
-keep class okhttp3.HttpUrl { *; }
-keep class okhttp3.HttpUrl$Companion { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn javax.annotation.**

# --- org.json (wire protocol / conversation JSON) ---
-keep class org.json.** { *; }
-dontwarn org.json.**

# --- Jetpack Compose (runtime consumer rules cover Composer; keep generated lambda types) ---
-keep class androidx.compose.runtime.Composer { *; }
-keep class androidx.compose.runtime.Applier { *; }
-keep class androidx.compose.runtime.ComposableLambda { *; }
-keep class androidx.compose.runtime.internal.ComposableLambdaImpl { *; }
-dontwarn androidx.compose.**

# --- Manifest-referenced entry points ---
-keep class live.koharu.pcremote.notif.RemoteNotificationListener { *; }
-keep class live.koharu.pcremote.MainActivity { *; }
-keep class live.koharu.pcremote.BuildConfig { *; }

# --- App data/model classes (JSON protocol parsing, conversation persistence) ---
-keep class live.koharu.pcremote.net.** { *; }
-keep class live.koharu.pcremote.ai.** { *; }
-keep class live.koharu.pcremote.notif.** { *; }
-keep class live.koharu.pcremote.update.** { *; }
-keep class live.koharu.pcremote.qr.** { *; }
-keep class live.koharu.pcremote.PcRemoteViewModel { *; }
-keep class live.koharu.pcremote.UiState { *; }
-keep class live.koharu.pcremote.ScreenUi { *; }
-keep class live.koharu.pcremote.UpdateUi { *; }
-keep class live.koharu.pcremote.ExecutedAction { *; }
-keep class live.koharu.pcremote.TouchMode { *; }
