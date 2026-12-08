#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p out
case "${1:-app}" in
  check)
    if [[ -f checks/Check.java ]]; then checker=Check; else checker=SmokeCheck; fi
    javac -encoding UTF-8 -d out src/*.java "checks/$checker.java"
    shift; exec java -cp out "$checker" "$@";;
  worker) javac -encoding UTF-8 -d out src/*.java; shift; exec java -cp out KitchenWorker "$@";;
  app) javac -encoding UTF-8 -d out src/*.java; exec java -cp out App;;
  *) echo 'Usage: ./run.sh [check [A-E] | worker NAME [--crash] | app]'; exit 2;;
esac
