#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
python3 scripts/apple-roots.py
(cd admin && npm ci --ignore-scripts && npm run build)
(cd server && sh mvnw clean package)
DIST_BUILD_TARGET=local bash scripts/dc build api
