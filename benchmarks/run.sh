#!/usr/bin/env bash
# The EulerSketch benchmark, from one command. See README.md in this folder.
#
#   ./run.sh                    the full run: every dataset up to 100,000,000 values
#   ./run.sh --smoke            the CI run: sizes up to 1,000, checked against the committed results
#   ./run.sh --max-size 1000000 a shorter run
#   ./run.sh --only NAME[,NAME] some datasets only
#   ./run.sh --write-truth      also rewrite the committed ground truth (only when the catalog changes)
#
# Needs Rust (cargo), Java 25 and Maven, and Python 3.9 or later. Generated data goes to
# $ESBENCH_CACHE (default: a folder under the system temp directory) and is deleted as it is used.
set -euo pipefail
cd "$(dirname "$0")"

MAX=100000000; SMOKE=0; ONLY=""; WRITE_TRUTH=0
while [ $# -gt 0 ]; do
  case "$1" in
    --smoke) SMOKE=1; MAX=1000 ;;
    --max-size) MAX="$2"; shift ;;
    --only) ONLY="$2"; shift ;;
    --write-truth) WRITE_TRUTH=1 ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
  shift
done

if [ "$WRITE_TRUTH" = 1 ] && { [ "$MAX" != 100000000 ] || [ -n "$ONLY" ]; }; then
  echo "--write-truth rewrites the committed ground truth, so it needs the full run: no --smoke, --max-size or --only" >&2
  exit 2
fi

CACHE="${ESBENCH_CACHE:-${TMPDIR:-/tmp}/eulersketch-benchmark}"
PARTS="$CACHE/parts"
rm -rf "$PARTS"; mkdir -p "$CACHE/data" "$PARTS"
mkdir -p truth backgrounds

echo "== Building"
cargo build --release --locked --quiet
BENCH=target/release/esbench
(cd .. && mvn -q -N install && mvn -q -pl java install -DskipTests)
(cd compare && mvn -q compile dependency:build-classpath -Dmdep.outputFile=target/classpath.txt)
JAVA="java -Xmx6g --enable-native-access=ALL-UNNAMED -cp compare/target/classes:$(cat compare/target/classpath.txt) bench.Compare"

$BENCH catalog > datasets.json
$BENCH levels > "$PARTS/levels.csv"

# The datasets on which KLL and t-digest are measured next to EulerSketch.
RANK_SET=" api_latency_ms page_load_ms session_length_s order_values payments file_sizes_bytes network_flow_bytes metric_with_defaults bimodal_latency_ms lognormal_4_1 pareto_15 exponential_100 normal_100_15 uniform_0_1000 loguniform_12_decades "
if [ "$SMOKE" = 1 ]; then RANK_SIZES=1000; else RANK_SIZES=1000000,10000000; fi

for name in $($BENCH list --max-size "$MAX"); do
  if [ -n "$ONLY" ] && [[ ",$ONLY," != *",$name,"* ]]; then continue; fi
  echo "== $name"
  data="$CACHE/data/$name.f64"
  $BENCH generate "$name" --out "$data" --max-size "$MAX"
  if [ "$WRITE_TRUTH" = 1 ]; then
    $BENCH truth "$name" --data "$data" --truth-dir truth --background-dir backgrounds --max-size "$MAX"
  fi
  $BENCH measure "$name" --data "$data" --truth-dir truth --out-dir "$PARTS" --max-size "$MAX"
  $JAVA sizes "$name" "$data" "$PARTS/$name.sketches.tsv" "$PARTS/$name.compare.csv"
  if [[ "$RANK_SET" == *" $name "* ]]; then
    $JAVA rank "$name" "$data" "$PARTS/$name.sketches.tsv" "truth/$name.csv" "$PARTS/$name.rank.csv" "$RANK_SIZES" 5,8
  fi
  rm -f "$data" "$PARTS/$name.sketches.tsv"
done

if [ -z "$ONLY" ]; then
  echo "== Two-sample tests, standard deviation and speed"
  if [ "$SMOKE" = 1 ]; then FLAG=--smoke; else FLAG=""; fi
  $BENCH tests --out-dir "$PARTS" $FLAG
  $BENCH speed --out-dir "$PARTS" $FLAG
  if [ "$WRITE_TRUTH" = 1 ]; then $BENCH pair-backgrounds --background-dir backgrounds; fi
fi
$JAVA versions > "$PARTS/versions.csv"

if [ "$SMOKE" = 1 ]; then
  python3 report.py check "$PARTS"
elif [ -n "$ONLY" ] || [ "$MAX" != 100000000 ]; then
  echo "A partial run: results are in $PARTS and the committed results are unchanged."
else
  # The bucket counts behind the "sketch's own histogram" figure.
  $BENCH buckets api_latency_ms --level 3 --size 1000000 > "$PARTS/buckets_api_latency_ms_level_3.csv"
  python3 report.py publish "$PARTS"
  cp "$PARTS/buckets_api_latency_ms_level_3.csv" results/
  python3 report.py render
fi
echo "== Done"
