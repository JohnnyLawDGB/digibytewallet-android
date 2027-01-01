# Only with -PkeepMediaPlayer=true, for scripts/check-media-apk.py: no screen starts the player yet, so R8 leaves
# all of it out and there would be nothing to check. MEDIA-UI deletes this file and the property.
-keep class app.aroundtheblock.wallet.media.AssetMediaPlayer { public *; }
-keep class app.aroundtheblock.wallet.media.AssetMediaPlayer$Companion { public *; }
# What play() is given. Nothing makes one yet, and R8 cuts the code behind a parameter that can only be null.
-keep class app.aroundtheblock.wallet.core.media.MediaOutcome$Ready { *; }
-keep class app.aroundtheblock.wallet.core.media.MediaFile { *; }
-keep class app.aroundtheblock.wallet.core.media.MediaContainer { *; }
