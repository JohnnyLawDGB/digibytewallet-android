#!/usr/bin/env bash
# Makes the good files MediaFileCheckTest must accept, a fraction of a second each. Needs ffmpeg; run it here.
# The hostile files are built in code (MediaTestFiles.kt).
set -euo pipefail
cd "$(dirname "$0")"
V=(-f lavfi -i "testsrc=size=64x48:rate=10:duration=0.5")
A=(-f lavfi -i "sine=frequency=440:sample_rate=48000:duration=0.5")
ff() { ffmpeg -hide_banner -loglevel error -y "$@"; }
BE=(-fflags +bitexact -flags:v +bitexact -flags:a +bitexact -map_metadata -1)
ff "${V[@]}" "${A[@]}" "${BE[@]}" -c:v libx264 -preset veryslow -pix_fmt yuv420p -c:a aac -b:a 16k plain.mp4
ff "${V[@]}" "${A[@]}" "${BE[@]}" -c:v libx264 -preset veryslow -pix_fmt yuv420p -c:a aac -b:a 16k -movflags +faststart -metadata title=T -metadata artist=A tagged.mp4
ff "${V[@]}" "${A[@]}" "${BE[@]}" -c:v libx264 -preset veryslow -pix_fmt yuv420p -c:a aac -b:a 16k -movflags frag_keyframe+empty_moov+default_base_moof fragmented.mp4
ff "${V[@]}" "${A[@]}" "${BE[@]}" -c:v libx264 -preset veryslow -pix_fmt yuv420p -c:a aac -b:a 16k -f mov quicktime.mov
ff "${V[@]}" "${A[@]}" "${BE[@]}" -c:v libx264 -preset veryslow -pix_fmt yuv420p -c:a aac -b:a 16k \
  -encryption_scheme cenc-aes-ctr -encryption_key 00112233445566778899aabbccddeeff -encryption_kid 0123456789abcdef0123456789abcdef protected.mp4
ff "${V[@]}" "${BE[@]}" -c:v libvpx-vp9 -b:v 20k vp9.webm
ff "${A[@]}" "${BE[@]}" -c:a aac -b:a 16k sound.m4a
ff "${A[@]}" "${BE[@]}" -c:a libmp3lame -b:a 32k tagged.mp3
ff "${A[@]}" "${BE[@]}" -c:a libmp3lame -b:a 32k -id3v2_version 0 -write_xing 0 bare.mp3
ff "${A[@]}" "${BE[@]}" -c:a libopus -b:a 16k sound.ogg
ff -f lavfi -i "sine=frequency=440:sample_rate=8000:duration=0.2" "${BE[@]}" sound.wav
ff -f lavfi -i "sine=frequency=440:sample_rate=8000:duration=0.2" "${BE[@]}" sound.flac
