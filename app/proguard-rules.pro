-repackageclasses ''
-allowaccessmodification
# BouncyCastle refers to JDK-only classes it never reaches on Android.
-dontwarn org.bouncycastle.**
