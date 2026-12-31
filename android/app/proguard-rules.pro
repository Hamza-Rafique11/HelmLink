# Keep BouncyCastle Ed25519 and WebRTC JNI bindings intact
-keep class org.webrtc.** { *; }
-keep class org.bouncycastle.crypto.params.Ed25519** { *; }
-keep class org.bouncycastle.crypto.signers.Ed25519** { *; }
