#!/usr/bin/env bash
# CI only. Refuse an existing server directory, bind to loopback and whitelist the two clients.
set -euo pipefail
platform="$1"
version="$2"
backend="$3"
mkdir smoke
mkdir -p smoke/plugins/CloverRep
cp dist/CloverRep-1.9.0.jar smoke/plugins/
fetch=(curl -fsSL --retry 4 --connect-timeout 20 --max-time 180
  -A "CloverRep-CI/1.9.0 (https://github.com/slyphmp4/CloverRep)")

case "$platform" in
  paper)
    case "$version" in
      26.2) build=135 ;;
      26.3) build=277 ;;
      26.4) build=71 ;; # 26.4 alpha, distinct from 26.4.1
      *) exit 2 ;;
    esac
    meta="$("${fetch[@]}" "https://fill.papermc.io/v3/projects/paper/versions/$version/builds/$build")"
    url="$(jq -er '.downloads["server:default"].url' <<< "$meta")"
    sha="$(jq -er '.downloads["server:default"].checksums.sha256' <<< "$meta")"
    "${fetch[@]}" "$url" -o smoke/server.jar
    printf '%s  %s\n' "$sha" smoke/server.jar | sha256sum --strict --check
    ;;
  purpur)
    [[ $version == 26.4 ]]
    "${fetch[@]}" "https://api.purpurmc.org/v2/purpur/26.4/2667/download" -o smoke/server.jar
    echo '0a0720b1cb2f372c6f4c9019b390e5eb38fbfa30a222c6e79798ccd571733b03  smoke/server.jar' | sha256sum --strict --check
    ;;
  cardboard)
    mkdir smoke/mods
    loader=0.20.1
    case "$version" in
      26.2)
        loader=0.19.3
        api=0.161.0+26.2
        bridge=26.2.27
        sha=04289962aeeff84201afdf5b5d02e40a89acdff33fc00ccae4f06d6ddd1e938a ;;
      26.3)
        api=0.166.2+26.3
        bridge=26.3.1
        sha=3b9d4fee10978c2317ab3232100ddfaedd913f62d620ed59a11d4e8173ab2b68 ;;
      26.4)
        api=0.169.3+26.4
        bridge=26.4.1
        sha=518486d3156979914e6d65e08733d67fad05c4fbb6cbaf2622fc6ee3667ea8dc ;;
      *) exit 2 ;;
    esac
    "${fetch[@]}" "https://meta.fabricmc.net/v2/versions/loader/$version/$loader/1.1.2/server/jar" -o smoke/server.jar
    "${fetch[@]}" "https://github.com/slyphmp4/Cardboard/releases/download/v$bridge/Cardboard-$bridge.jar" -o smoke/mods/Cardboard.jar
    printf '%s  %s\n' "$sha" smoke/mods/Cardboard.jar | sha256sum --strict --check
    api_meta="$("${fetch[@]}" "https://api.modrinth.com/v2/project/P7dR8mSH/version?game_versions=%5B%22$version%22%5D&loaders=%5B%22fabric%22%5D")"
    file="$(jq -ec --arg api "$api" 'first(.[] | select(.version_number == $api) | .files[] | select(.primary))' <<< "$api_meta")"
    "${fetch[@]}" "$(jq -er .url <<< "$file")" -o smoke/mods/fabric-api.jar
    printf '%s  %s\n' "$(jq -er .hashes.sha512 <<< "$file")" smoke/mods/fabric-api.jar | sha512sum --strict --check
    ;;
  *) exit 2 ;;
esac

if [[ $version == 26.4 && $backend == local ]]; then
  "${fetch[@]}" https://github.com/PlaceholderAPI/PlaceholderAPI/releases/download/2.12.3/PlaceholderAPI-2.12.3.jar -o smoke/plugins/PlaceholderAPI.jar
  echo 'fde03259f5af6938f3c33eeb4d814000a1adabf1d2304ce14970be81f609a437  smoke/plugins/PlaceholderAPI.jar' | sha256sum --strict --check
fi

cat > smoke/plugins/CloverRep/config.yml <<EOF
storage:
  type: "$backend"
  auto-save-ticks: 1200
display:
  below-name:
    enabled: true
mysql:
  host: "127.0.0.1"
  port: 13306
  database: cloverrep
  user: clover
  password: fixture-only
  ssl-mode: REQUIRED
  allow-public-key-retrieval: false
EOF
cat > smoke/plugins/CloverRep/messages.yml <<'EOF'
messages:
  status: ['CR_BACKEND=%backend%,%available%']
  checkdb-success: ['CR_DB=%players%,%votes%']
  backup-success: ['CR_BACKUP=%file%']
  reload-success: ['CR_RELOAD_OK']
  backup-error: ['CR_FAILURE=%error%']
  checkdb-error: ['CR_FAILURE=%error%']
  success: ['CR_SCORE=%target%,%reputation%']
  self-vote-error: ['CR_SELF']
  already-voted: ['CR_DUPLICATE']
  no-permission: ['CR_DENIED']
EOF
printf 'eula=true\n' > "smoke/eula.txt"
cat > "smoke/server.properties" <<'EOF'
online-mode=false
white-list=true
enforce-secure-profile=false
server-ip=127.0.0.1
server-port=25565
network-compression-threshold=-1
view-distance=2
simulation-distance=2
difficulty=peaceful
level-type=minecraft:flat
generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}]}
EOF
# Offline UUIDs for the only two test clients on the loopback interface.
cat > "smoke/whitelist.json" <<'EOF'
[
  {"uuid":"455890f5-44f7-3f63-8f52-2aa8027144de","name":"CloverOne"},
  {"uuid":"5757094a-4b7c-3f01-92a4-10f9c8e7cea1","name":"CloverTwo"}
]
EOF
