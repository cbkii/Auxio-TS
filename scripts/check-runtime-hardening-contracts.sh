#!/usr/bin/env bash

# Structural regression gates for low-risk TS18 runtime hardening.

fail() {
  printf 'FAILED: %s\n' "$1" >&2
  exit 1
}

require_file() {
  [ -f "$1" ] || fail "required file is missing: $1"
}

require_contains() {
  local file=$1
  local text=$2
  grep -Fq -- "$text" "$file" || fail "$file is missing required contract: $text"
}

require_absent() {
  local file=$1
  local text=$2
  if grep -Fq -- "$text" "$file"; then
    fail "$file contains obsolete/forbidden contract: $text"
  fi
}

service='app/src/main/java/org/oxycblt/auxio/AuxioService.kt'
startup_notification='app/src/main/java/org/oxycblt/auxio/playback/service/PlaybackStartupNotification.kt'
start_contract='app/src/main/java/org/oxycblt/auxio/playback/service/ForegroundServiceStartContract.kt'
playback_fragment='app/src/main/java/org/oxycblt/auxio/playback/service/PlaybackServiceFragment.kt'
doc='docs/architecture/STARTUP_PROFILES_BENCHMARKS.md'

for file in "$service" "$startup_notification" "$start_contract" "$playback_fragment" "$doc"; do
  require_file "$file"
done

require_contains "$start_contract" 'ContextCompat.startForegroundService(context, markRequired(intent))'
require_contains "$service" 'ensureImmediateForegroundIfRequired(intent)'
require_contains "$service" 'startupForegroundActive'
require_contains "$service" 'PlaybackNotificationChannel.markPublicationRequested()'
require_contains "$startup_notification" 'PlaybackNotificationChannel.id'
require_contains "$startup_notification" 'IntegerTable.PLAYBACK_NOTIFICATION_CODE'

for file in \
  app/src/main/java/org/oxycblt/auxio/BootReceiver.kt \
  app/src/main/java/org/oxycblt/auxio/playback/service/BluetoothHeadsetReceiver.kt \
  app/src/main/java/org/oxycblt/auxio/playback/service/MediaButtonReceiver.kt \
  app/src/main/java/org/oxycblt/auxio/headunit/topway/TopwayMusicBridgeReceiver.kt \
  app/src/main/java/org/oxycblt/auxio/tasker/Start.kt; do
  require_contains "$file" 'ForegroundServiceStartContract.start(context, serviceIntent)'
done
require_contains app/src/topwayCompat/java/com/tw/music/view/MusicWidgetProvider.kt \
  'ForegroundServiceStartContract.markRequired(serviceIntent)'

require_contains "$playback_fragment" 'TopwayProgressTickerPolicy.directive('
require_contains "$playback_fragment" 'playing = playbackManager.progression.isPlaying'
require_contains "$playback_fragment" 'mode.sendsTopwayBroadcasts && playing && !running'
require_contains "$playback_fragment" '(!mode.sendsTopwayBroadcasts || !playing) && running'
require_contains "$playback_fragment" 'if (playStateChanged) reconcileTopwayProgressTicker()'
require_absent "$playback_fragment" 'startTopwayProgressTicker()'

require_contains "$doc" 'schema version: `3`'
require_contains "$doc" '`app/src/main/generated/baselineProfiles/startup-prof.txt`'
require_contains "$doc" 'The former `standard` flavour is retired'
require_contains "$doc" 'published Auxio-TS release APK: `arm64-v8a` only'

# Check the actual MainActivity cold/warm entry paths, not merely a detached policy.
# Cold rejection must dominate all service, scan and deferred playback work; warm
# rejection must dominate setIntent and route/transport work.
python3 - <<'PY' || exit 1
from pathlib import Path
import re
s = Path("app/src/main/java/org/oxycblt/auxio/MainActivity.kt").read_text()
cold = s.split("override fun onResume()", 1)[1].split("override fun onNewIntent", 1)[0]
warm = s.split("override fun onNewIntent(intent: Intent)", 1)[1].split("private fun setupTheme", 1)[0]
cold_gate = cold.split("if (intent?.action == LauncherPreparationActivity.LEGACY_ACTION)", 1)[1].split("val serviceClass", 1)[0]
warm_gate = warm.split("if (intent.action == LauncherPreparationActivity.LEGACY_ACTION)", 1)[1].split("clearIntentRoutingState", 1)[0]
assert "finish()" in cold_gate and "return@trace" in cold_gate
assert re.search(r'\{\s*L\.w\("[^"\n]*"\)\s*return\s*\}', warm_gate), "warm return must be in the retired-action block"
for body, marker in ((cold, "return@trace"), (warm, "return")):
    prefix = body.split(marker, 1)[0]
    for forbidden in ("startService(", "playDeferred(", "issueTrustedUserVisibleStart(", "setIntent(", "startIntentAction(", "requestUserLauncherRoute(", "requestGenericStartupRoute(", "requestExplicitRoute("):
        assert forbidden not in prefix, forbidden
PY

bash ./scripts/check-native-abi-contracts.sh || fail 'native ABI contract gate failed'

printf 'SUCCESS: TS18 runtime hardening contracts passed\n' >&2
