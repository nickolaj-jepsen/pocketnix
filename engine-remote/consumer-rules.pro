# SshCrypto's provider names these; nothing else reaches them, so R8 would drop them.
-keep class org.bouncycastle.jcajce.provider.asymmetric.edec.KeyFactorySpi$Ed25519 { <init>(); }
-keep class org.bouncycastle.jcajce.provider.asymmetric.edec.KeyFactorySpi$X25519 { <init>(); }
-keep class org.bouncycastle.jcajce.provider.asymmetric.edec.SignatureSpi$Ed25519 { <init>(); }
-keep class org.bouncycastle.jcajce.provider.asymmetric.edec.KeyPairGeneratorSpi$X25519 { <init>(); }
-keep class org.bouncycastle.jcajce.provider.asymmetric.edec.KeyAgreementSpi$X25519 { <init>(); }
-keepnames class org.bouncycastle.jcajce.provider.asymmetric.edec.BCEdDSAPublicKey
-keepnames class org.bouncycastle.jcajce.provider.asymmetric.edec.BCEdDSAPrivateKey

# Reached only by sshj's PEM key files, which the app has none of: engine-remote leaves out their library.
-dontwarn org.bouncycastle.openssl.**
-dontwarn org.bouncycastle.operator.**
