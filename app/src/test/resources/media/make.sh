#!/usr/bin/env bash
# Makes the files the player's tests must refuse, and two more it must play, a few frames each, and two long ones. Needs ffmpeg;
# run it here. The other good files are core's (core/src/test/resources/media), and the rest is built in code.
set -euo pipefail
cd "$(dirname "$0")"
v() { echo "-f lavfi -i testsrc=size=$1:rate=${2:-10}:duration=${3:-0.3}"; }
A="-f lavfi -i sine=frequency=440:sample_rate=48000:duration=0.3"
BE="-fflags +bitexact -flags:v +bitexact -flags:a +bitexact -map_metadata -1"
ff() { ffmpeg -hide_banner -loglevel error -y "$@"; }
# shellcheck disable=SC2046,SC2086
{
ff $(v 64x48) $BE -c:v libx265 -x265-params log-level=none -pix_fmt yuv420p -tag:v hvc1 hevc.mp4
ff -f lavfi -i color=size=3840x2160:rate=10:duration=0.1 $BE -c:v libx264 -preset ultrafast -pix_fmt yuv420p 4k.mp4
ff $(v 64x48 90) $BE -c:v libx264 -preset veryslow -pix_fmt yuv420p 90fps.mp4
ff $(v 64x48) $(v 48x64) $BE -map 0 -map 1 -c:v libx264 -preset veryslow -pix_fmt yuv420p two-videos.mp4
ff $A $BE -c:a ac3 -b:a 64k ac3.mp4
ff -f lavfi -i color=size=1080x1920:rate=10:duration=0.1 $BE -c:v libx264 -preset veryslow -pix_fmt yuv420p portrait.mp4
# As tall phones record their screen, at the level such a picture needs (5).
ff -f lavfi -i color=size=1080x2220:rate=10:duration=0.1 $BE -c:v libx264 -preset veryslow -pix_fmt yuv420p tall.mp4
# A quarter of an hour each, for tests that need a file to go on.
L="-f lavfi -i color=size=64x48:rate=1:duration=900 -f lavfi -i anullsrc=sample_rate=8000:channel_layout=mono:duration=900"
ff $L $BE -c:v libx264 -preset veryslow -pix_fmt yuv420p -c:a aac -b:a 8k long.mp4
ff $L $BE -c:v libx264 -preset veryslow -pix_fmt yuv420p -c:a aac -b:a 8k -movflags frag_keyframe+empty_moov+default_base_moof long-fragmented.mp4
# 24 bits need the longer header of a WAV, which also names the speakers: for one channel, the one in front.
ff -f lavfi -i sine=frequency=440:sample_rate=8000:duration=0.3 $BE -ac 1 -c:a pcm_s24le mono24.wav
# VP9 in a profile that is not played: 4:4:4, and ten bits.
ff $(v 128x96) $BE -c:v libvpx-vp9 -b:v 20k -pix_fmt yuv444p vp9-444.mp4
ff $(v 128x96) $BE -c:v libvpx-vp9 -b:v 20k -pix_fmt yuv420p10le vp9-ten.mp4
ff $(v 128x96) $BE -c:v libvpx-vp9 -b:v 20k -pix_fmt yuv420p vp9.mp4
# The file says the size of its first pictures, and then they are 4K.
for codec in libvpx libvpx-vp9; do
  for size in 128x96 3840x2160; do ff -f lavfi -i color=size=$size:rate=10:duration=0.3 $BE -c:v $codec -b:v 20k -pix_fmt yuv420p "$codec-$size.ivf"; done
done
./vp8-mp4.py vp8-grows.mp4 128 96 libvpx-128x96.ivf libvpx-3840x2160.ivf
ff -safe 0 -f concat -i <(printf "file '%s'\n" "$PWD/libvpx-vp9-128x96.ivf" "$PWD/libvpx-vp9-3840x2160.ivf") $BE -c copy vp9-grows.mp4
rm libvpx*.ivf
}
