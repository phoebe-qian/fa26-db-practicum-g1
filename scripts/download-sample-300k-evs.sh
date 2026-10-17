#!/bin/sh
# Download Washington electric-vehicle registrations into data/sample-300k-evs.csv.
# No login or API key. Running this again replaces the file.
set -eu
root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
dest="$root/data/sample-300k-evs.csv"
url='https://data.wa.gov/resource/f6w7-q2d2.csv?$select=dol_vehicle_id,make,county,model_year,electric_range,ev_type&$limit=400000'
tmp=$(mktemp "${TMPDIR:-/tmp}/sample-300k-evs.XXXXXX")
trap 'rm -f "$tmp"' EXIT
curl -fsSL "$url" -o "$tmp"
mv "$tmp" "$dest"
trap - EXIT
echo "Wrote $dest"
