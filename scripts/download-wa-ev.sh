#!/bin/sh
# Download the Washington EV registration extract used for scan timings.
# No login or API key. A second run replaces data/wa-ev.csv.
set -eu
root=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
dest="$root/data/wa-ev.csv"
url='https://data.wa.gov/resource/f6w7-q2d2.csv?$select=dol_vehicle_id,make,county,model_year,electric_range,ev_type&$limit=400000'
tmp=$(mktemp "${TMPDIR:-/tmp}/wa-ev.XXXXXX")
trap 'rm -f "$tmp"' EXIT
curl -fsSL "$url" -o "$tmp"
mv "$tmp" "$dest"
trap - EXIT
echo "Wrote $dest"
