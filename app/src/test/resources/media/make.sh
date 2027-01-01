#!/usr/bin/env bash
# Makes the files the player's tests must refuse, and one more it must play, a few frames each, and two long ones. Needs ffmpeg;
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
# A minute each, so that a test with a loaded machine under it does not meet the end of the file.
L="-f lavfi -i color=size=64x48:rate=5:duration=60 -f lavfi -i anullsrc=sample_rate=8000:channel_layout=mono:duration=60"
ff $L $BE -c:v libx264 -preset veryslow -pix_fmt yuv420p -c:a aac -b:a 8k minute.mp4
ff $L $BE -c:v libx264 -preset veryslow -pix_fmt yuv420p -c:a aac -b:a 8k -movflags frag_keyframe+empty_moov+default_base_moof minute-fragmented.mp4
}
