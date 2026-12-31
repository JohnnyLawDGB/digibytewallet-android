# Only with -PkeepMediaPlayer=true, for scripts/check-media-apk.py: no screen starts the player yet, so R8 leaves
# all of it out and there would be nothing to check. MEDIA-UI deletes this file and the property.
-keep class app.aroundtheblock.wallet.media.AssetMediaPlayer { public *; }
-keep class app.aroundtheblock.wallet.media.AssetMediaPlayer$Companion { public *; }
