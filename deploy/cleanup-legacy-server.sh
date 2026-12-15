#!/usr/bin/env bash
set -Eeuo pipefail

umask 077

if [[ "${EUID:-$(id -u)}" -ne 0 ]]; then
  echo "Run this script as root on the production server." >&2
  exit 1
fi

deploy_user="deploy"
deploy_root="/opt/listentogether"
site_conf="/www/server/panel/vhost/nginx/podcast.still-fantasy.com.conf"
new_site_root="/www/wwwroot/podcast.still-fantasy.com"
legacy_root="/www/wwwroot/podcast-together"
legacy_uploads="$legacy_root/server/data/uploads"
current_uploads="$deploy_root/data/uploads"
old_pm2_app="podcast-together-api"
site_origin="https://podcast.still-fantasy.com"
timestamp="$(date -u +%Y%m%dT%H%M%SZ)"

legacy_paths=(
  /www/wwwroot/allcanlisten-release-20260611-130713
  /www/wwwroot/allcanlisten-release-20260611-131346
  /www/wwwroot/allcanlisten-release-20260611-132204
  /www/wwwroot/podcast-together.backup.20260624-145858
  /www/wwwroot/podcast-together.backup.20260624-151158
  /www/wwwroot/podcast-together.backup.20260624-154812
  /www/wwwroot/podcast-together.backup.20260624-160409
  /www/wwwroot/podcast-together.backup.20260624-161141
  /www/wwwroot/podcast-together.backup.20260624-161952
  /www/wwwroot/podcast-together.failed.20260611-135324
  /www/wwwroot/podcast-together_tmp
  /www/wwwroot/podcast-together
)

if [[ -x /www/server/nginx/sbin/nginx ]]; then
  nginx_bin="/www/server/nginx/sbin/nginx"
elif command -v nginx >/dev/null 2>&1; then
  nginx_bin="$(command -v nginx)"
else
  echo "Nginx executable was not found." >&2
  exit 2
fi

for command_name in cmp curl docker findmnt pm2 python3 readlink ss; do
  if ! command -v "$command_name" >/dev/null 2>&1; then
    echo "Required command is missing: $command_name" >&2
    exit 2
  fi
done

for required_path in "$site_conf" "$new_site_root" "$current_uploads"; do
  if [[ ! -e "$required_path" ]]; then
    echo "Required path is missing: $required_path" >&2
    exit 3
  fi
done

if [[ ! -d "$legacy_root" || -L "$legacy_root" ]]; then
  echo "Legacy production root is missing or is a symbolic link: $legacy_root" >&2
  exit 3
fi

if ! curl --fail --silent --show-error http://127.0.0.1:18080/healthz | grep -qx 'ok'; then
  echo "The new web container is not healthy." >&2
  exit 4
fi

container_health="$(docker inspect listentogether-api-1 listentogether-web-1 \
  --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}missing{{end}}')"
if grep -qv '^healthy$' <<< "$container_health"; then
  echo "One or more new containers are not healthy." >&2
  exit 4
fi

if ps -eo args | grep -q '[p]odcast-together/server/dist/index.js'; then
  echo "The legacy PM2 application is not stopped." >&2
  exit 5
fi

if ss -ltn | awk 'NR > 1 {print $4}' | grep -Eq '(^|:)3001$'; then
  echo "Port 3001 is still listening." >&2
  exit 5
fi

if [[ -d "$legacy_uploads" ]]; then
  if find "$legacy_uploads" -type l -print -quit | grep -q .; then
    echo "Legacy uploads contain a symbolic link; refusing automatic cleanup." >&2
    exit 6
  fi

  legacy_upload_count=0
  while IFS= read -r -d '' source_file; do
    relative_path="${source_file#"$legacy_uploads"/}"
    destination_file="$current_uploads/$relative_path"
    if [[ ! -f "$destination_file" ]] || ! cmp -s "$source_file" "$destination_file"; then
      echo "Upload was not migrated or differs: $relative_path" >&2
      exit 6
    fi
    legacy_upload_count=$((legacy_upload_count + 1))
  done < <(find "$legacy_uploads" -type f -print0)
else
  legacy_upload_count=0
fi

legacy_cookie="$legacy_root/server/data/qq-music-cookie.txt"
current_cookie="$deploy_root/data/qq-music-cookie.txt"
if [[ -f "$legacy_cookie" ]] && { [[ ! -f "$current_cookie" ]] || ! cmp -s "$legacy_cookie" "$current_cookie"; }; then
  echo "The runtime cookie was not migrated or differs." >&2
  exit 6
fi

for target in "${legacy_paths[@]}"; do
  expected="/www/wwwroot/$(basename "$target")"
  resolved="$(readlink -f -- "$target")"
  if [[ "$target" != "$expected" || "$resolved" != "$expected" || ! -d "$target" || -L "$target" ]]; then
    echo "Refusing unexpected cleanup target: $target -> $resolved" >&2
    exit 7
  fi
  while IFS= read -r mount_target; do
    if [[ "$mount_target" == "$resolved" || "$mount_target" == "$resolved/"* ]]; then
      echo "Refusing to remove a path containing a mount point: $mount_target" >&2
      exit 7
    fi
  done < <(findmnt -rn -o TARGET)
done

install -d -m 750 -o "$deploy_user" -g "$deploy_user" "$deploy_root/backups"
nginx_backup="$deploy_root/backups/nginx-pre-legacy-cleanup-$timestamp.conf"
manifest="$deploy_root/backups/legacy-cleanup-$timestamp.txt"
cp -a "$site_conf" "$nginx_backup"
chown "$deploy_user:$deploy_user" "$nginx_backup"
chmod 600 "$nginx_backup"

{
  echo "Legacy cleanup at $timestamp"
  echo "Verified legacy uploads: $legacy_upload_count"
  for target in "${legacy_paths[@]}"; do
    printf '%s|' "$target"
    du -sb "$target" | awk '{print $1 " bytes"}'
  done
} > "$manifest"
chown "$deploy_user:$deploy_user" "$manifest"
chmod 600 "$manifest"

temporary_conf="$(mktemp "$(dirname "$site_conf")/.podcast.still-fantasy.com.conf.XXXXXX")"
temporary_challenge="$(mktemp)"
cleanup() {
  rm -f "$temporary_conf" "$temporary_challenge"
}
trap cleanup EXIT
cp --preserve=mode,ownership "$site_conf" "$temporary_conf"

python3 - "$temporary_conf" <<'PY'
import sys

path = sys.argv[1]
old_root = "root /www/wwwroot/podcast-together/dist;"
new_root = "root /www/wwwroot/podcast.still-fantasy.com;"
with open(path, "r", encoding="utf-8") as source:
    config = source.read()
if config.count(old_root) != 2:
    raise SystemExit("Expected exactly two legacy Nginx root directives")
config = config.replace(old_root, new_root)
with open(path, "w", encoding="utf-8") as output:
    output.write(config)
PY

mv -f "$temporary_conf" "$site_conf"
temporary_conf=""

restore_nginx() {
  cp -a "$nginx_backup" "$site_conf"
  chown root:root "$site_conf"
  "$nginx_bin" -t
  "$nginx_bin" -s reload
}

if ! "$nginx_bin" -t; then
  echo "Nginx validation failed; restoring its original configuration." >&2
  restore_nginx
  exit 8
fi
"$nginx_bin" -s reload

public_health=""
for _attempt in {1..20}; do
  if public_health="$(curl --fail --silent --show-error --max-time 5 \
      --resolve podcast.still-fantasy.com:443:127.0.0.1 \
      "$site_origin/healthz" 2>/dev/null)" && [[ "$public_health" == "ok" ]]; then
    break
  fi
  public_health=""
  sleep 1
done
if [[ "$public_health" != "ok" ]]; then
  echo "Health check failed after moving the Nginx site root; restoring it." >&2
  restore_nginx
  exit 9
fi

challenge_file="$(find "$new_site_root/.well-known/acme-challenge" -maxdepth 1 -type f -print -quit 2>/dev/null || true)"
if [[ -n "$challenge_file" ]]; then
  challenge_name="$(basename "$challenge_file")"
  if ! curl --fail --silent --show-error --max-time 10 \
      --resolve podcast.still-fantasy.com:80:127.0.0.1 \
      "http://podcast.still-fantasy.com/.well-known/acme-challenge/$challenge_name" \
      > "$temporary_challenge" || ! cmp -s "$challenge_file" "$temporary_challenge"; then
    echo "ACME challenge check failed after moving the Nginx site root; restoring it." >&2
    restore_nginx
    exit 10
  fi
fi

pm2 delete "$old_pm2_app"
pm2 save --force
find /root/.pm2/logs -maxdepth 1 -type f -name 'podcast-together-api-*.log' -delete 2>/dev/null || true
find /root/.pm2/pids -maxdepth 1 -type f -name 'podcast-together-api-*.pid' -delete 2>/dev/null || true

available_before="$(df -B1 --output=avail / | tail -n 1 | tr -d ' ')"
for target in "${legacy_paths[@]}"; do
  rm -rf --one-file-system -- "$target"
done
available_after="$(df -B1 --output=avail / | tail -n 1 | tr -d ' ')"
freed_bytes=$((available_after - available_before))

for target in "${legacy_paths[@]}"; do
  if [[ -e "$target" ]]; then
    echo "Cleanup target still exists: $target" >&2
    exit 11
  fi
done

if [[ "$(curl --fail --silent --show-error --max-time 20 "$site_origin/healthz")" != "ok" ]]; then
  echo "Production health check failed after legacy cleanup." >&2
  exit 12
fi

echo "Legacy pre-Docker deployments were removed."
echo "Verified legacy uploads: $legacy_upload_count"
echo "Cleanup manifest: $manifest"
echo "Nginx backup: $nginx_backup"
echo "Approximate bytes freed: $freed_bytes"
echo "Production health: $site_origin/healthz -> ok"
