# Verified handoff skill test

Two-assistant simulation following SKILL.md literally: capture in workspace A (default store, task ID only), verify in workspace B at same HEAD (drift), reconcile by transferring code separately, verify again (match), rerun named test, missing checkpoint, unknown schema, version history.

- PASS skill mentions checkpoint capture 
- PASS skill mentions checkpoint verify 
- PASS CLI implements "capture" 
- PASS CLI implements "verify" 
- PASS CLI implements "inspect" 
- PASS CLI implements "resume" 
- PASS same HEAD both workspaces 9fa10cfe
- PASS A capture exit 0 c0084fec3884553a2c000c4d0f685e files=2 -> /tmp/tmpgq5uvbhp/store/cancel-fix.json
- PASS checkpoint in default store 
- PASS checkpoint not in repo 
- PASS decision recorded 
- PASS hypothesis unverified 
- PASS B verify DRIFT exit 2 
- PASS drift names both files 
- PASS B after reconcile MATCH exit 0 
- PASS named test reruns and passes in B 
- PASS missing checkpoint INDETERMINATE exit 3 {
  "status": "INDETERMINATE",
  "reasons": [
    "INVALIDATING: checkpoint unreadable/invalid: /tmp/tmpgq5uvbhp/store/n
- PASS unknown schema INDETERMINATE 
- PASS history preserves versions 2 versions

19/19 checks passed.
