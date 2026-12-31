# Keep WebRTC JNI bindings intact
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# Keep BouncyCastle Ed25519 cryptography classes intact
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# Keep ZXing QR scanner activities and decoding classes intact
-keep class com.journeyapps.barcodescanner.** { *; }
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**

# Keep OkHttp / Okio internal platform helpers clean under R8
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.naming.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn org.jspecify.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.crypto.tink.**
