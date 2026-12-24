#!/usr/bin/env python3
"""What the AI's MCP tools do, against the disposable Server DB of live-server-up.sh (run via its measure.sh).

Calls the very functions behind the MCP tools list_plannable_parameters, apply_measurement_plan and
get_plan_status (Server M3.1) with a synthetic planner. It has no way to register a capability
snapshot: what can be requested is only what the device itself has reported.

  measure.sh list    <vehicle_id>
  measure.sh request <vehicle_id> <purpose> <parameter_id>:<rate_hz> ...
  measure.sh status  <vehicle_id> <plan_revision_id>
  measure.sh start-recording  <vehicle_id>
  measure.sh recording-status <vehicle_id> <recording_request_id>
"""
import json
import sys
from uuid import UUID

from product_v1.measurement import service
from product_v1.measurement.direct import request_measurement_change
from product_v1.principal import Principal

action, vehicle, *rest = sys.argv[1:]
who = Principal("synthetic-e2e|planner", frozenset({"planner"}), frozenset({UUID(vehicle)}))
if action == "list":
    out = service.list_plannable_parameters(who, vehicle)
elif action == "request":
    purpose, *items = rest
    parameters = [{"parameter_id": i.rsplit(":", 1)[0], "rate_hz": float(i.rsplit(":", 1)[1])} for i in items]
    out = request_measurement_change(who, vehicle, purpose, parameters)
elif action == "status":
    out = service.get_plan_status(who, vehicle, rest[0])
elif action == "start-recording":
    from product_v1.recording.service import request_recording_start
    out = request_recording_start(who, vehicle)
elif action == "recording-status":
    from product_v1.recording.service import get_recording_status
    out = get_recording_status(who, vehicle, rest[0])
else:
    sys.exit(__doc__)
print(json.dumps(out, default=str))
