# Keep Compose & core models for release builds
-keep class org.pumpkinpocket.core.** { *; }

# Keep baked build configuration (role, baked URLs/secret)
-keep class org.pumpkinpocket.BuildConfig { *; }
