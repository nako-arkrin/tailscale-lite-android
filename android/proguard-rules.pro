# Keep all classes with native methods
-keepclasseswithmembernames class * {
    native <methods>;
}

# gomobile's consumer rules keep its generated JNI classes and interfaces.
-keepclassmembers class * implements libtailscale.AppContext {
    public *** getInstallSource(...);
    public *** shouldUseGoogleDNSFallback(...);
    public *** log(...);
    public *** encryptToPref(...);
    public *** decryptFromPref(...);
    public *** getStateStoreKeysJSON(...);
    public *** getDeviceName(...);
    public *** getOSVersion(...);
    public *** getSDKInt(...);
    public *** isChromeOS(...);
    public *** isClientLoggingEnabled(...);
    public *** getInterfacesAsJson(...);
    public *** getSyspolicy*(...);
    public *** hardwareAttestation*(...);
    public *** bindSocketToNetwork(...);
    public *** getUserCACertsPEM(...);
}
-keepclassmembers class * implements libtailscale.IPNService {
    public *** id(...);
    public *** updateVpnStatus(...);
    public *** close(...);
    public *** disconnectVPN(...);
    public *** newBuilder(...);
}
-keepclassmembers class * implements libtailscale.NotificationCallback {
    public *** onNotify(...);
}
-keepclassmembers class * implements libtailscale.VPNServiceBuilder { public <methods>; }
-keepclassmembers class * implements libtailscale.ParcelFileDescriptor { public <methods>; }
-keepclassmembers class * implements libtailscale.InputStream { public <methods>; }

# Keep specific classes from Tink library
-keep class com.google.crypto.tink.** { *; }

# Ignore warnings about missing Error Prone annotations
-dontwarn com.google.errorprone.annotations.**

# Keep Error Prone annotations if referenced
-keep class com.google.errorprone.annotations.** { *; }

# Keep Google HTTP Client classes
-keep class com.google.api.client.http.** { *; }
-dontwarn com.google.api.client.http.**

# Keep Joda-Time classes
-keep class org.joda.time.** { *; }
-dontwarn org.joda.time.**
