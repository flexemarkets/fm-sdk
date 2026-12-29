#!/usr/bin/env python3
"""Hold the route fixtures and the wire fixtures to fm-server's OpenAPI spec.

check-parity.py proves the three SDKs agree with each other; nothing in it can
notice all three being wrong together. The route fixtures say where each client call goes
and what answers it, and every SDK runs every case -- so a fixture that fits
the server's own description of its API holds all three SDKs to the server at
once.

``sdks/contract/openapi.json`` is fm-server's, copied by ``make sync-spec``
with the commit it came from in ``sdks/contract/SOURCE``. fm-server generates
it from its routes and Jackson's view of its shapes and fails its build when it
drifts, so the spec is what the server serves, not what
someone remembers it serving.

What is checked, for each request in ``sdks/fixtures/routes/routes.json``:

- the method and path are an operation in the spec (a superseded one passes,
  and is listed with --verbose: the SDKs should move off it);
- every query parameter sent is one the operation takes, and every required
  one is sent;
- the request body fits the operation's request schema: no field the server
  does not read, and each one the type the server reads;
- the response the fixture stands in for fits the operation's 2XX schema, or
  the error schema for a refusal: no field the server never writes, and each
  one the type it writes.

And each wire fixture whose ``type`` names a schema in the spec has a payload
that fits it.

    ./scripts/check-spec.py [--verbose]

Exit 0 when everything fits, 1 when anything does not.
"""

from __future__ import annotations

import argparse
import glob
import json
import re
import sys
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parent.parent
SPEC = ROOT / "sdks" / "contract" / "openapi.json"
ROUTES = ROOT / "sdks" / "fixtures" / "routes" / "routes.json"
FIXTURES = ROOT / "sdks" / "fixtures"

#: Differences the SDKs keep on purpose, each with why. A key is the place the
#: problem is reported at, as the report prints it.
EXEMPTIONS: dict[str, str] = {
    "routes.json createUser request 1 (POST /api/v1/users) body.roles":
        "the server ignores roles when it creates a user: one is created "
        "with the server's default role whatever create_user is asked for. Kept until the SDKs' "
        "create_user signature is decided.",
    "routes.json clearAll request 1 (POST /api/v1/marketplaces/1/calls/all)":
        "the SDKs POST an empty object to a route that takes no body; the server ignores it.",
    "routes.json passTurn request 1 (POST /api/v1/marketplaces/1/markets/15/phase/pass)":
        "as clearAll: an empty object to a route that takes no body.",
}


class Spec:
    def __init__(self, document: dict[str, Any]):
        self.document = document
        self.schemas: dict[str, Any] = document.get("components", {}).get("schemas", {})
        self.operations: list[tuple[str, list[str], str, dict[str, Any]]] = []
        for path, item in document.get("paths", {}).items():
            for method, operation in item.items():
                self.operations.append((method.upper(), path.strip("/").split("/"), path, operation))

    def operation(self, method: str, path: str) -> tuple[str, dict[str, Any]] | None:
        """The operation a request reaches: literal segments outrank a variable, as Spring's matching does."""
        segments = path.split("?", 1)[0].strip("/").split("/")
        best: tuple[int, str, dict[str, Any]] | None = None
        for op_method, template, template_path, operation in self.operations:
            if op_method != method or len(template) != len(segments):
                continue
            literal = 0
            for want, got in zip(template, segments):
                if want.startswith("{") and want.endswith("}"):
                    if not got:
                        break
                elif want == got:
                    literal += 1
                else:
                    break
            else:
                if best is None or literal > best[0]:
                    best = (literal, template_path, operation)
        return None if best is None else (best[1], best[2])

    def resolve(self, schema: dict[str, Any]) -> dict[str, Any]:
        while "$ref" in schema:
            schema = self.schemas.get(schema["$ref"].rsplit("/", 1)[-1], {})
        return schema


def _json_type(value: Any) -> str:
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "boolean"
    if isinstance(value, int):
        return "integer"
    if isinstance(value, float):
        return "number"
    if isinstance(value, str):
        return "string"
    if isinstance(value, list):
        return "array"
    return "object"


def fits(spec: Spec, schema: dict[str, Any], value: Any, where: str, problems: list[str]) -> None:
    """Whether a value fits a schema, in what the SDKs depend on: names and JSON types."""
    schema = spec.resolve(schema)
    if "oneOf" in schema:
        # Two handlers on one route answer one shape or the other.
        attempts = []
        for alternative in schema["oneOf"]:
            found: list[str] = []
            fits(spec, alternative, value, where, found)
            if not found:
                return
            attempts.append(found)
        problems.extend(min(attempts, key=len))
        return
    expected = schema.get("type")
    if expected is None or value is None:
        # Any JSON, or a null: the spec says which fields a primitive makes
        # certain (required), and those are checked by the object below.
        return
    actual = _json_type(value)
    if expected == "number" and actual == "integer":
        actual = "number"
    if actual != expected:
        problems.append(f"{where}: a {actual} where the server has a {expected}"
                        + (f" ({schema['format']})" if "format" in schema else ""))
        return
    if expected == "string" and "enum" in schema and value not in schema["enum"]:
        problems.append(f"{where}: {value!r} is not one of {schema['enum']}")
    elif expected == "array":
        for i, element in enumerate(value):
            fits(spec, schema.get("items", {}), element, f"{where}[{i}]", problems)
    elif expected == "object":
        properties = schema.get("properties")
        if properties is None:
            extra = schema.get("additionalProperties")
            if isinstance(extra, dict):
                for key, element in value.items():
                    fits(spec, extra, element, f"{where}.{key}", problems)
            return
        for key, element in value.items():
            if key not in properties:
                problems.append(f"{where}.{key}: not a field of the server's shape")
            else:
                fits(spec, properties[key], element, f"{where}.{key}", problems)
        for key in schema.get("required", []):
            if key in value and value[key] is None:
                problems.append(f"{where}.{key}: null where the server always writes a value")


def check_routes(spec: Spec, verbose: bool) -> list[str]:
    problems: list[str] = []
    superseded: set[str] = set()
    for case in json.loads(ROUTES.read_text())["cases"]:
        for i, request in enumerate(case["requests"]):
            where = f"routes.json {case['call']} request {i + 1} ({request['method']} {request['path']})"
            found = spec.operation(request["method"], request["path"])
            if found is None:
                problems.append(f"{where}: no such operation in the spec")
                continue
            template, operation = found
            if operation.get("deprecated"):
                superseded.add(f"{request['method']} {template} -> {operation.get('x-superseded', {}).get('by')}")

            takes = {p["name"]: p for p in operation.get("parameters", []) if p["in"] == "query"}
            sent = request.get("query", {})
            for name in sent:
                if name not in takes:
                    problems.append(f"{where}: query parameter {name!r} is not one the server takes")
            for name, parameter in takes.items():
                if parameter.get("required") and name not in sent:
                    problems.append(f"{where}: required query parameter {name!r} is not sent")

            if "body" in request and request.get("contentType", "application/json").startswith("application/json"):
                body_schema = (operation.get("requestBody", {}).get("content", {})
                               .get("application/json", {}).get("schema"))
                if body_schema is None:
                    problems.append(f"{where}: sends a JSON body the operation does not take")
                else:
                    fits(spec, body_schema, request["body"], f"{where} body", problems)

            response = request.get("response", {})
            if "body" not in response or not str(response.get("contentType", "application/json")).startswith(
                    "application/json"):
                continue
            answer = "2XX" if 200 <= int(response.get("status", 200)) < 300 else "default"
            answer_schema = (operation.get("responses", {}).get(answer, {}).get("content", {})
                             .get("application/json", {}).get("schema"))
            if answer_schema is None:
                if answer == "2XX" and response["body"] not in (None, "", {}):
                    problems.append(f"{where}: answers a body where the server answers none")
                continue
            fits(spec, answer_schema, response["body"], f"{where} response", problems)
    if verbose and superseded:
        print("superseded routes the SDKs still call:")
        for route in sorted(superseded):
            print(f"  {route}")
    return problems


# An SDK type whose wire shape the server names otherwise, for a fixture that
# was constructed rather than captured from a route.
WIRE_NAMES = {
    "Order": "OrderDto",  # the spec's Order is the domain object /orders/by-sessions answers
}


def _captured_schema(spec: Spec, fixture: dict[str, Any], payload: Any) -> dict[str, Any] | None:
    """
    What the route a fixture was captured from answers: the SDK's type name is
    not always the server's (an SDK's Order is the wire's OrderDto, and the
    spec's Order is the domain object /orders/by-sessions answers).
    """
    captured = fixture.get("source", {}).get("captured", {}) if isinstance(fixture.get("source"), dict) else {}
    route = captured.get("path") if isinstance(captured, dict) else None
    if not route:
        return None
    method, _, route = route.rpartition(" ")
    path = "/api" + route if not route.startswith("/api") else route
    found = spec.operation(method or captured.get("method", "GET"), path)
    if found is None:
        return None
    schema = (found[1].get("responses", {}).get("2XX", {}).get("content", {})
              .get("application/json", {}).get("schema"))
    if not schema:
        return None
    resolved = spec.resolve(schema)
    if resolved.get("type") == "array" and not isinstance(payload, list):
        # A fixture captured from a list holds one of its elements.
        return resolved.get("items", {})
    return schema


def check_wire_fixtures(spec: Spec, verbose: bool) -> list[str]:
    problems: list[str] = []
    unnamed: list[str] = []
    for path in sorted(glob.glob(str(FIXTURES / "*.json"))):
        fixture = json.loads(Path(path).read_text())
        if not isinstance(fixture, dict) or "type" not in fixture or "payload" not in fixture:
            continue
        payload = fixture["payload"]
        schema = _captured_schema(spec, fixture, payload)
        if schema is None:
            name = re.sub(r"\[\]$", "", fixture["type"])
            name = WIRE_NAMES.get(name, name)
            if name not in spec.schemas:
                unnamed.append(f"{Path(path).name} ({fixture['type']})")
                continue
            schema = {"$ref": f"#/components/schemas/{name}"}
            if isinstance(payload, list):
                schema = {"type": "array", "items": schema}
        fits(spec, schema, payload, Path(path).name, problems)
    if verbose and unnamed:
        print(f"wire fixtures of a type the spec does not name ({len(unnamed)}): " + ", ".join(unnamed))
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    spec = Spec(json.loads(SPEC.read_text()))
    problems = check_routes(spec, args.verbose) + check_wire_fixtures(spec, args.verbose)
    reported = [p for p in problems if p.split(":", 1)[0] not in EXEMPTIONS]
    if reported:
        print(f"spec: {len(reported)} place(s) where the fixtures and fm-server's spec disagree:\n")
        for problem in reported:
            print(f"  - {problem}")
        print("\nA fixture that does not fit the spec stands for an answer the server does not give, or a "
              "request it does not take, and all three SDKs are tested against it. Fix the fixture -- and the "
              "SDKs, if they were built to it -- or, for a difference kept on purpose, record it in EXEMPTIONS "
              "with the reason.")
        return 1
    source = (SPEC.parent / "SOURCE").read_text().strip() if (SPEC.parent / "SOURCE").exists() else "unknown"
    print(f"spec ok: every route fixture and typed wire fixture fits fm-server's spec ({source})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
