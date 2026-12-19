#!/usr/bin/env bash
# bash scripts/test-deploy.sh — 실제 배포 스크립트를 가짜 HOME과 명령으로 실행한다.
set -euo pipefail
deploy=$(cd "$(dirname "$0")" && pwd)/deploy.sh
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
mkdir -p bin record_site/{scripts,nginx,proxy,monitoring/{prometheus,loki,alloy}}
touch record_site/{.env.enc,nginx/default.conf,proxy/squid.conf} \
      record_site/monitoring/{prometheus/{prometheus,alerts}.yml,loki/loki-config.yml,alloy/config.alloy}
echo "echo hardening >> \"\$TRACE\"" > record_site/scripts/check-hardening.sh
touch record_site/scripts/watchdog.sh
echo 'echo DB_PASSWORD=fake' > bin/sops
echo ':' > bin/sleep
echo "if [[ \$1 == - ]]; then cat >/dev/null; fi" > bin/crontab
cat > bin/docker <<'MOCK'
#!/usr/bin/env bash
set -eu
case "$*" in
  "login "*) cat >/dev/null ;;
  "inspect "*lol-nginx) echo probe ;;
  "inspect "*) echo "sha256:$(printf '%064d' 1)" ;;
  "compose "*" up -d --no-build --remove-orphans") echo up >> "$TRACE" ;;
  "compose "*" up -d --no-build")
    echo rollback >> "$TRACE"
    [[ $SCENARIO != compose-failure ]] ;;
  "restart lol-nginx") echo restart >> "$TRACE" ;;
  "run "*http://backend:8080/actuator/health)
    echo health >> "$TRACE"
    [[ $SCENARIO == normal ]] || exit 1
    echo '{"status":"UP"}' ;;
  "exec "*mysqldump*) echo fake ;;
  "exec "*sha256sum*) sha256sum nginx/default.conf ;;
  "exec lol-frontend timeout "*|"run "*http://1.1.1.1) exit 1 ;;
  "run "*CONNECT*ddragon*) echo '200 Connection established' ;;
  "run "*CONNECT*supportxmr*) echo 403 ;;
  pull*|create*|export*|rm*|image*|logout*) ;;
  *) echo unexpected >> "$TRACE"; exit 1 ;;
esac
MOCK
chmod +x bin/*
repo=ghcr.io/kimgyuhyun/record_site
digest=$(printf '%064d' 2)

check(){
  local scenario=$1 expected_status=$2 expected_trace=$3 message=$4 status=0
  : > trace
  env -i PATH="$tmp/bin:/usr/bin:/bin" HOME="$tmp" TRACE="$tmp/trace" SCENARIO="$scenario" \
    TAG=test GHCR_USER=fake GHCR_TOKEN=fake \
    BACKEND_REF="$repo-backend@sha256:$digest" FRONTEND_REF="$repo-frontend@sha256:$digest" \
    timeout 30 bash "$deploy" >output 2>&1 || status=$?
  if [[ $status != "$expected_status" || $(<trace) != "$expected_trace" || $(<output) != *"$message"* ]]; then
    echo "FAIL $scenario (exit $status)"
    tail -4 output
    uniq -c trace
    exit 1
  fi
  echo "PASS $scenario"
}

failed=$'up\nrestart'$(printf '\nhealth%.0s' {1..30})
check normal 0 $'up\nrestart\nhealth\nhardening' 'deploy OK'
check rollback 1 "$failed"$'\nrollback\nrestart' 'rolled back to previous images'
check compose-failure 1 "$failed"$'\nrollback' 'rollback compose up failed'
