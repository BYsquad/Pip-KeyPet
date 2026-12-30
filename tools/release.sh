#!/bin/bash
# Builds the firmware and packs it for the panel (docs/index.html): docs/firmware/firmware.js holds every part of the
# image with the address it goes to, base64, so the page flashes it with nothing to install and from a local file too.
# The parts go to their own addresses (not one merged image): NVS between them - the pet, the settings, the phone's
# bond - stays as it is.
#   tools/release.sh            (run in an activated ESP-IDF 6.1.1 environment)
set -e
cd "$(dirname "$0")/.."
export KEYPET_PUBLIC=1 # nobody's private extras in it (private/)
(cd firmware && idf.py -B build-release reconfigure build >/dev/null)
python tools/pack_firmware.py
# Upload these assets alongside keypet-c.bin, including the reverse patches.
patches=$(mktemp -d firmware/build-release/deltas.XXXXXX)
uv run --python 3.11 --with detools==0.53.1 python tools/ota_delta.py firmware/build-release/keypet.bin --output "$patches"
echo "Дельты для этого релиза: $patches"
