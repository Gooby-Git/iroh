#!/bin/bash
# RT-0: reuse_gate on the real tree and on the fixtures (ok must PASS, each bad_* must FAIL). Last line "# reuse_gate selftest PASS".
cd "$(dirname "$0")/.." || exit 2
rc=0; F=tools/reuse-gate-fixtures
python3 -I tools/reuse_gate.py >/dev/null || { echo "real tree FAIL"; rc=1; }
python3 -I tools/reuse_gate.py --root $F/ok --manifest $F/ok/manifest.tsv >/dev/null || { echo "ok fixture FAIL"; rc=1; }
for b in bad_header bad_notice bad_excluded ; do
  python3 -I tools/reuse_gate.py --root $F/$b --manifest $F/$b/manifest.tsv >/dev/null && { echo "$b unexpectedly PASSED"; rc=1; }
done
# GPL-3.0 inbound check: a proprietary licence row must fail
T=$(mktemp -d); cp -r $F/ok/. $T/; sed -i 's/\tLGPL-3.0[a-z-]*\t/\tProprietary\t/' $T/manifest.tsv
python3 -I tools/reuse_gate.py --root $T --manifest $T/manifest.tsv >/dev/null && { echo "bad_licence unexpectedly PASSED"; rc=1; }
rm -rf $T
# RT-1: a capture file in the tree fails (fixture built here: *.ircap is git-ignored)
T=$(mktemp -d); cp -r $F/ok/. $T/; touch $T/meta.ircap
python3 -I tools/reuse_gate.py --root $T --manifest $T/manifest.tsv >/dev/null && { echo "bad_capture unexpectedly PASSED"; rc=1; }
rm -rf $T
[ $rc = 0 ] && echo "# reuse_gate selftest PASS" || echo "# reuse_gate selftest FAIL"; exit $rc
