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
  "inspect --format {{.Image}} "*)
    [[ $SCENARIO != "missing-${4#lol-}" ]] || exit 1
    echo "sha256:$(printf '%064d' 1)" ;;
  "inspect --format {{.Config.Image}} lol-backend")
    [[ $SCENARIO != missing-backend ]] || exit 1
    if [[ $SCENARIO == tag ]]; then echo backend:latest; else echo "$OLD_BACKEND"; fi ;;
  "inspect --format {{.Config.Image}} lol-frontend")
    [[ $SCENARIO != missing-frontend ]] || exit 1
    echo "$OLD_FRONTEND" ;;
  "compose "*" up -d --no-build --remove-orphans") echo up >> "$TRACE" ;;
  "compose "*" up -d --no-build")
    echo rollback >> "$TRACE"
    [[ $BACKEND_IMAGE == "$OLD_BACKEND" && $FRONTEND_IMAGE == "$OLD_FRONTEND" ]] || exit 1
    touch restored
    [[ $SCENARIO != compose-failure ]] ;;
  "restart lol-nginx")
    echo restart >> "$TRACE"
    [[ ! -f restored || $SCENARIO != restart-failure ]] ;;
  "run "*http://backend:8080/actuator/health)
    echo health >> "$TRACE"
    [[ $SCENARIO == normal || ( -f restored && $SCENARIO != unhealthy ) ]] || exit 1
    echo '{"status":"UP"}' ;;
  "exec lol-nginx wget "*"Host: kdagg.kozow.com http://127.0.0.1/")
    echo frontend >> "$TRACE"
    [[ $SCENARIO != frontend-502 ]] || exit 1
    echo '<div id="root"></div>' ;;
  "exec lol-nginx wget "*"Host: kdagg.kozow.com http://127.0.0.1/api/champion-tips?championId=1&sort=recent&size=1")
    echo backend >> "$TRACE"
    [[ $SCENARIO != backend-502 ]] || exit 1
    echo '{"tips":[],"totalCount":0,"hasNext":false}' ;;
  "exec "*mysqldump*)
    echo fake
    [[ $SCENARIO != backup-killed ]] || exit 137 ;;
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
success='previous images restored and verified'
failures=0

check(){
  local scenario=$1 expected_status=$2 expected_trace=$3 message=$4 status=0
  : > trace
  rm -f record_site/restored
  env -i PATH="$tmp/bin:/usr/bin:/bin" HOME="$tmp" TRACE="$tmp/trace" SCENARIO="$scenario" \
    TAG=test GHCR_USER=fake GHCR_TOKEN=fake \
    OLD_BACKEND="$repo-backend@sha256:$(printf '%064d' 3)" OLD_FRONTEND="$repo-frontend@sha256:$(printf '%064d' 4)" \
    BACKEND_REF="$repo-backend@sha256:$digest" FRONTEND_REF="$repo-frontend@sha256:$digest" \
    timeout 30 bash "$deploy" >output 2>&1 || status=$?
  if [[ $status != "$expected_status" || $(<trace) != "$expected_trace" || $(<output) != *"$message"* ||
        ( $scenario != rollback && $(<output) == *"$success"* ) ||
        ( $scenario != normal && $(<output) == *'deploy OK'* ) ]]; then
    echo "FAIL $scenario (exit $status)"
    tail -4 output
    uniq -c trace
    failures=$((failures + 1))
    return
  fi
  echo "PASS $scenario"
}

failed=$'up\nrestart'$(printf '\nhealth%.0s' {1..30})
check normal 0 $'up\nrestart\nhealth\nhardening' 'deploy OK'
restarted="$failed"$'\nrollback\nrestart'
check missing-backend 1 "$failed" 'rollback unavailable: missing or invalid backend digest'
check missing-frontend 1 "$failed" 'rollback unavailable: missing or invalid frontend digest'
check tag 1 "$failed" 'rollback unavailable: missing or invalid backend digest'
check rollback 1 "$restarted"$'\nhealth\nfrontend\nbackend' "$success"
check compose-failure 1 "$failed"$'\nrollback' 'rollback compose up failed'
check restart-failure 1 "$restarted" 'rollback nginx restart failed'
check unhealthy 1 "$restarted$(printf '\nhealth%.0s' {1..30})" 'rollback backend health check failed'
check frontend-502 1 "$restarted"$'\nhealth\nfrontend' 'rollback nginx frontend check failed'
check backend-502 1 "$restarted"$'\nhealth\nfrontend\nbackend' 'rollback nginx backend check failed'

# 덤프가 중간에 죽으면 배포를 멈추고, 잘린 파일이 백업으로 남거나 정상 백업을 보관 개수에서 밀어내지 않아야 한다.
backups=record_site/backups
rm -f "$backups"/*
for i in {01..10}; do echo ok > "$backups/loldb-202601$i-000000.sql.gz"; done
before=$(ls "$backups")
check backup-killed 1 '' 'mysqldump failed (exit 137)'
if [[ $(ls -A "$backups") != "$before" ]]; then
  echo "FAIL backup-killed: backups changed"
  ls -A "$backups"
  failures=$((failures + 1))
fi
exit "$failures"
