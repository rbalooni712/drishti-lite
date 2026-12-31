#!/bin/bash
# Fetch the kepyur analog video decoder (gilankpam/kepyur, GPL-2.0).
#
# Colour needs a chroma demodulator locked to the colour burst and a comb or
# notch to keep colour out of the brightness. DRISHTI's own video_demod.cpp
# does luminance only; kepyur does the whole job and is already proven on a
# phone through sumir47/Fpv_viewer, so colour_video.cpp wraps it rather than
# reimplementing it.
#
# LICENCE: kepyur is GPL-2.0. It is fetched here and NOT committed to this
# repository, so this repo stays as it is and the dependency is explicit.
# A DRISHTI build that links it is a combined work under GPL-2.0, with the
# source-release obligations that carries. Build without running this script
# and colour_video.cpp compiles to a stub: the app still works, nativeColourAvailable()
# reports false, and the monochrome picture is unaffected.
#
# Pinned to the commit sumir47/Fpv_viewer tests against.
set -e
cd "$(dirname "$0")"

REV=3c9f51de9e75b96e75b0ef01772fdecc4b49eb98
DIR=third_party/kepyur

if [ ! -d "$DIR/.git" ]; then
  mkdir -p "$DIR"
  git -C "$DIR" init -q
  git -C "$DIR" remote add origin https://github.com/gilankpam/kepyur.git
fi
git -C "$DIR" fetch -q --depth 1 origin "$REV"
git -C "$DIR" checkout -q FETCH_HEAD

if [ ! -f "$DIR/native/dsp/sources.cmake" ]; then
  echo "kepyur checked out but native/dsp/sources.cmake is missing - wrong revision?" >&2
  exit 1
fi

echo "kepyur ready at $(git -C "$DIR" rev-parse --short HEAD) in $(pwd)/$DIR"
