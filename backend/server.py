import hashlib
import hmac
import http.client
import ipaddress
import json
import os
import re
import secrets
import sqlite3
import threading
import time
import ssl
import uuid
from urllib.parse import parse_qs, urlsplit
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ENV_FILE = Path(__file__).with_name(".env")
if ENV_FILE.exists():
    for line in ENV_FILE.read_text(encoding="utf-8").splitlines():
        key, separator, value = line.partition("=")
        if separator and key.strip() and not key.strip().startswith("#"):
            os.environ.setdefault(key.strip(), value.strip())

DB_PATH = os.environ.get("OTP_DB_PATH", str(Path(__file__).with_name("otp.sqlite3")))
DB_HOST = os.environ.get("DB_HOST", "")
DB_PORT = int(os.environ.get("DB_PORT", "5432"))
DB_NAME = os.environ.get("DB_NAME", "")
DB_USER = os.environ.get("DB_USER", "")
DB_PASSWORD = os.environ.get("DB_PASSWORD", "")
DB_SSLMODE = os.environ.get("DB_SSLMODE", "prefer")
API_KEY = os.environ.get("OTP_API_KEY", "")
OTP_PEPPER = os.environ.get("OTP_PEPPER", "").encode()
GATEWAY_URL = os.environ.get("GATEWAY_URL", "").rstrip("/")
GATEWAY_API_KEY = os.environ.get("GATEWAY_API_KEY", "")
OTP_TTL_SECONDS = int(os.environ.get("OTP_TTL_SECONDS", "300"))
MAX_ATTEMPTS = int(os.environ.get("OTP_MAX_ATTEMPTS", "5"))
MAX_PER_PHONE_WINDOW = int(os.environ.get("OTP_MAX_PER_PHONE_WINDOW", "3"))
MAX_PER_IP_WINDOW = int(os.environ.get("OTP_MAX_PER_IP_WINDOW", "10"))
RATE_WINDOW_SECONDS = int(os.environ.get("OTP_RATE_WINDOW_SECONDS", "600"))
MAX_VERIFY_PER_PHONE_WINDOW = int(os.environ.get("OTP_MAX_VERIFY_PER_PHONE_WINDOW", "15"))
MAX_VERIFY_PER_IP_WINDOW = int(os.environ.get("OTP_MAX_VERIFY_PER_IP_WINDOW", "30"))
MAX_AUTH_FAILURES_PER_MINUTE = int(os.environ.get("OTP_MAX_AUTH_FAILURES_PER_MINUTE", "20"))
TRUST_PROXY = os.environ.get("OTP_TRUST_PROXY", "false").lower() == "true"
PORT = int(os.environ.get("OTP_PORT", "8090"))
_schema_ready = set()
_schema_lock = threading.Lock()


class WindowRateLimiter:
    """Small process-local limiter for repeated authentication failures."""
    def __init__(self):
        self._lock = threading.Lock()
        self._events = {}

    def allow(self, key, limit, window_seconds, now=None):
        now = time.monotonic() if now is None else now
        with self._lock:
            started, count = self._events.get(key, (now, 0))
            if now - started >= window_seconds:
                started, count = now, 0
            if count >= limit:
                self._events[key] = (started, count)
                return False
            self._events[key] = (started, count + 1)
            if len(self._events) > 2048:
                self._events = dict(sorted(
                    ((k, v) for k, v in self._events.items() if now - v[0] < window_seconds),
                    key=lambda item: item[1][0], reverse=True,
                )[:2048])
            return True

    def clear(self, key):
        with self._lock:
            self._events.pop(key, None)


_auth_failures = WindowRateLimiter()


class Database:
    def __init__(self, connection, postgres=False):
        self.connection = connection
        self.postgres = postgres

    def execute(self, query, params=()):
        if self.postgres:
            query = query.replace("?", "%s")
        return self.connection.execute(query, params)

    def close(self):
        self.connection.close()


def connect_db():
    postgres = bool(DB_HOST or os.environ.get("DATABASE_URL"))
    if postgres:
        try:
            import psycopg
            from psycopg.rows import dict_row
        except ImportError as exc:
            raise RuntimeError("Install backend dependencies with: pip install -r backend/requirements.txt") from exc
        if not os.environ.get("DATABASE_URL") and not all((DB_HOST, DB_NAME, DB_USER, DB_PASSWORD)):
            raise RuntimeError("Set DB_HOST, DB_NAME, DB_USER and DB_PASSWORD in backend/.env")
        if os.environ.get("DATABASE_URL"):
            url = os.environ["DATABASE_URL"]
            url_sslmode = parse_qs(urlsplit(url).query).get("sslmode", [DB_SSLMODE])[0]
            connection = psycopg.connect(os.environ["DATABASE_URL"], connect_timeout=5,
                                         sslmode=url_sslmode, autocommit=True, row_factory=dict_row)
        else:
            connection = psycopg.connect(host=DB_HOST, port=DB_PORT, dbname=DB_NAME,
                                         user=DB_USER, password=DB_PASSWORD, sslmode=DB_SSLMODE,
                                         connect_timeout=5, autocommit=True, row_factory=dict_row)
        db = Database(connection, postgres=True)
    else:
        connection = sqlite3.connect(DB_PATH, timeout=10, isolation_level=None)
        connection.row_factory = sqlite3.Row
        db = Database(connection)
        db.execute("PRAGMA busy_timeout = 10000")
        db.execute("PRAGMA journal_mode = WAL")
    schema_key = ("postgres", DB_HOST, DB_PORT, DB_NAME, DB_USER) if postgres else ("sqlite", DB_PATH)
    with _schema_lock:
        if schema_key not in _schema_ready:
            db.execute("""CREATE TABLE IF NOT EXISTS otp_challenges (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        phone TEXT NOT NULL,
        otp_hmac TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        expires_at INTEGER NOT NULL,
        attempts INTEGER NOT NULL DEFAULT 0,
        state TEXT NOT NULL,
        requester_ip TEXT NOT NULL,
        sms_id BIGINT
    )""")
            db.execute("CREATE INDEX IF NOT EXISTS idx_otp_subject ON otp_challenges(user_id, phone, created_at)")
            db.execute("CREATE INDEX IF NOT EXISTS idx_otp_phone_time ON otp_challenges(phone, created_at)")
            db.execute("CREATE INDEX IF NOT EXISTS idx_otp_ip_time ON otp_challenges(requester_ip, created_at)")
            db.execute("""CREATE TABLE IF NOT EXISTS otp_verification_attempts (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL,
        phone TEXT NOT NULL,
        requester_ip TEXT NOT NULL,
        created_at INTEGER NOT NULL
    )""")
            db.execute("CREATE INDEX IF NOT EXISTS idx_otp_verify_phone_time ON otp_verification_attempts(phone, created_at)")
            db.execute("CREATE INDEX IF NOT EXISTS idx_otp_verify_ip_time ON otp_verification_attempts(requester_ip, created_at)")
            _schema_ready.add(schema_key)
    return db


def is_local_database_host(host):
    if not host:
        return False
    if host.lower() == "localhost":
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def begin_transaction(db):
    db.execute("BEGIN" if db.postgres else "BEGIN IMMEDIATE")


def lock_rate_limit_keys(db, phone, requester_ip):
    if not db.postgres:
        return
    for key in sorted((f"phone:{phone}", f"ip:{requester_ip}")):
        db.execute("SELECT pg_advisory_xact_lock(hashtext(?))", (key,))


def parse_gateway_url(value):
    try:
        parsed = urlsplit(value)
        port = parsed.port
    except ValueError as exc:
        raise ValueError("SMS gateway URL is invalid") from exc
    if (parsed.scheme not in ("http", "https") or not parsed.hostname
            or parsed.username or parsed.password or parsed.path not in ("", "/")
            or parsed.query or parsed.fragment):
        raise ValueError("SMS gateway URL must be a plain HTTP or HTTPS base URL")
    return parsed, port


def normalize_phone(value):
    if not isinstance(value, str) or not re.fullmatch(r"\+[1-9][0-9]{6,14}", value):
        raise ValueError("phone_number must be in E.164 format, e.g. +14155550123")
    return value


def challenge_digest(challenge_id, user_id, phone, code):
    message = f"{challenge_id}|{user_id}|{phone}|{code}".encode()
    return hmac.new(OTP_PEPPER, message, hashlib.sha256).hexdigest()


def send_sms(phone, message):
    parsed, port = parse_gateway_url(GATEWAY_URL)
    payload = json.dumps({"phone_number": phone, "message": message, "sensitive": True}).encode()
    connection = None
    try:
        if parsed.scheme == "https":
            connection = http.client.HTTPSConnection(parsed.hostname, port, timeout=10,
                                                       context=ssl.create_default_context())
        else:
            connection = http.client.HTTPConnection(parsed.hostname, port, timeout=10)
        connection.request("POST", "/api/send", body=payload, headers={
            "Content-Type": "application/json", "X-API-Key": GATEWAY_API_KEY,
        })
        response = connection.getresponse()
        if not 200 <= response.status < 300:
            raise RuntimeError("SMS gateway rejected the message")
        response_body = response.read(65537)
        if len(response_body) > 65536:
            raise RuntimeError("SMS gateway response was too large")
        result = json.loads(response_body)
    except (OSError, http.client.HTTPException, TimeoutError, json.JSONDecodeError) as exc:
        raise RuntimeError("SMS gateway is unavailable") from exc
    finally:
        if connection is not None:
            connection.close()
    if not result.get("success") or not isinstance(result.get("sms_id"), int):
        raise RuntimeError("SMS gateway rejected the message")
    return result["sms_id"]


def request_otp(user_id, phone, requester_ip, deliver=send_sms, now=None):
    if not isinstance(user_id, str) or not 1 <= len(user_id) <= 128:
        raise ValueError("user_id must contain 1 to 128 characters")
    phone = normalize_phone(phone)
    now = int(time.time()) if now is None else int(now)
    challenge_id = str(uuid.uuid4())
    code = f"{secrets.randbelow(1_000_000):06d}"
    digest = challenge_digest(challenge_id, user_id, phone, code)

    db = connect_db()
    try:
        begin_transaction(db)
        lock_rate_limit_keys(db, phone, requester_ip)
        db.execute("UPDATE otp_challenges SET state='expired' WHERE state IN ('pending','active') AND expires_at <= ?", (now,))
        db.execute("DELETE FROM otp_verification_attempts WHERE created_at <= ?", (now - RATE_WINDOW_SECONDS,))
        retention_seconds = max(RATE_WINDOW_SECONDS, OTP_TTL_SECONDS) + RATE_WINDOW_SECONDS
        db.execute("DELETE FROM otp_challenges WHERE state IN ('expired','used','locked','failed','superseded') AND created_at <= ?",
                   (now - retention_seconds,))
        phone_count = db.execute("SELECT COUNT(*) AS count FROM otp_challenges WHERE phone=? AND created_at>?", (phone, now-RATE_WINDOW_SECONDS)).fetchone()["count"]
        ip_count = db.execute("SELECT COUNT(*) AS count FROM otp_challenges WHERE requester_ip=? AND created_at>?", (requester_ip, now-RATE_WINDOW_SECONDS)).fetchone()["count"]
        if phone_count >= MAX_PER_PHONE_WINDOW or ip_count >= MAX_PER_IP_WINDOW:
            db.execute("ROLLBACK")
            raise PermissionError("OTP request limit reached; try again later")
        db.execute("UPDATE otp_challenges SET state='superseded' WHERE user_id=? AND phone=? AND state IN ('pending','active')", (user_id, phone))
        db.execute("INSERT INTO otp_challenges(id,user_id,phone,otp_hmac,created_at,expires_at,state,requester_ip) VALUES(?,?,?,?,?,?,?,?)",
                   (challenge_id,user_id,phone,digest,now,now+OTP_TTL_SECONDS,"pending",requester_ip))
        db.execute("COMMIT")
    finally:
        db.close()

    try:
        sms_id = deliver(phone, f"Your verification code is {code}. It expires in {OTP_TTL_SECONDS // 60} minutes.")
    except Exception:
        db = connect_db()
        try:
            db.execute("UPDATE otp_challenges SET state='failed' WHERE id=? AND state='pending'", (challenge_id,))
        finally:
            db.close()
        raise

    db = connect_db()
    try:
        db.execute("UPDATE otp_challenges SET state='active',sms_id=? WHERE id=? AND state='pending'", (sms_id,challenge_id))
    finally:
        db.close()
    return {"success": True, "challenge_id": challenge_id, "expires_in": OTP_TTL_SECONDS, "sms_id": sms_id}


def verify_otp(user_id, phone, code, now=None, requester_ip="unknown"):
    phone = normalize_phone(phone)
    if not isinstance(user_id, str) or not 1 <= len(user_id) <= 128:
        raise ValueError("user_id must contain 1 to 128 characters")
    if not isinstance(code, str) or not re.fullmatch(r"[0-9]{6}", code):
        raise ValueError("code must be a six-digit string")
    now = int(time.time()) if now is None else int(now)
    db = connect_db()
    try:
        begin_transaction(db)
        lock_rate_limit_keys(db, phone, requester_ip)
        db.execute("DELETE FROM otp_verification_attempts WHERE created_at <= ?", (now - RATE_WINDOW_SECONDS,))
        db.execute("INSERT INTO otp_verification_attempts(id,user_id,phone,requester_ip,created_at) VALUES(?,?,?,?,?)",
                   (str(uuid.uuid4()), user_id, phone, requester_ip, now))
        phone_attempts = db.execute(
            "SELECT COUNT(*) AS count FROM otp_verification_attempts WHERE phone=? AND created_at>?",
            (phone, now - RATE_WINDOW_SECONDS),
        ).fetchone()["count"]
        ip_attempts = db.execute(
            "SELECT COUNT(*) AS count FROM otp_verification_attempts WHERE requester_ip=? AND created_at>?",
            (requester_ip, now - RATE_WINDOW_SECONDS),
        ).fetchone()["count"]
        if phone_attempts > MAX_VERIFY_PER_PHONE_WINDOW or ip_attempts > MAX_VERIFY_PER_IP_WINDOW:
            db.execute("COMMIT")
            raise PermissionError("OTP verification limit reached; try again later")
        if db.postgres:
            row = db.execute("SELECT * FROM otp_challenges WHERE user_id=? AND phone=? AND state='active' ORDER BY created_at DESC LIMIT 1 FOR UPDATE",
                             (user_id,phone)).fetchone()
        else:
            row = db.execute("SELECT * FROM otp_challenges WHERE user_id=? AND phone=? AND state='active' ORDER BY created_at DESC LIMIT 1",
                             (user_id,phone)).fetchone()
        if row is None or row["expires_at"] <= now:
            if row is not None:
                db.execute("UPDATE otp_challenges SET state='expired' WHERE id=?", (row["id"],))
            db.execute("COMMIT")
            return {"success": False, "verified": False, "error": "Invalid or expired code"}
        if row["attempts"] >= MAX_ATTEMPTS:
            db.execute("UPDATE otp_challenges SET state='locked' WHERE id=?", (row["id"],))
            db.execute("COMMIT")
            return {"success": False, "verified": False, "error": "Invalid or expired code"}
        submitted = challenge_digest(row["id"], user_id, phone, code)
        if not hmac.compare_digest(row["otp_hmac"], submitted):
            attempts = row["attempts"] + 1
            state = "locked" if attempts >= MAX_ATTEMPTS else "active"
            db.execute("UPDATE otp_challenges SET attempts=?,state=? WHERE id=?", (attempts,state,row["id"]))
            db.execute("COMMIT")
            return {"success": False, "verified": False, "error": "Invalid or expired code"}
        db.execute("UPDATE otp_challenges SET state='used' WHERE id=?", (row["id"],))
        db.execute("COMMIT")
        return {"success": True, "verified": True}
    finally:
        db.close()


class Handler(BaseHTTPRequestHandler):
    server_version = "OtpBackend/1.0"

    def log_message(self, fmt, *args):
        # Do not emit request bodies, phone numbers, or OTPs to access logs.
        message = fmt % args
        message = re.sub(r"(GET|POST|PUT|DELETE|OPTIONS) [^ ]+", lambda match: match.group(1) + " " + match.group(0).split(" ", 1)[1].split("?", 1)[0], message)
        print("%s - %s" % (self.client_address[0], message))

    def respond(self, status, data):
        body = json.dumps(data).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        self.wfile.write(body)

    def requester_ip(self):
        peer = self.client_address[0]
        if TRUST_PROXY:
            try:
                if ipaddress.ip_address(peer).is_loopback:
                    forwarded = self.headers.get("X-Forwarded-For", "").split(",", 1)[0].strip()
                    return str(ipaddress.ip_address(forwarded))
            except ValueError:
                pass
        return peer

    def do_POST(self):
        if self.path not in ("/otp/request", "/otp/verify"):
            self.respond(404, {"success": False, "error": "Not found"})
            return
        auth = self.headers.get("Authorization", "")
        requester_ip = self.requester_ip()
        if len(auth) > 512 or not hmac.compare_digest(auth.encode(), ("Bearer " + API_KEY).encode()):
            if not _auth_failures.allow(requester_ip, MAX_AUTH_FAILURES_PER_MINUTE, 60):
                self.respond(429, {"success": False, "error": "Too many authentication failures"})
                return
            self.respond(401, {"success": False, "error": "Unauthorized"})
            return
        _auth_failures.clear(requester_ip)
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if size < 1 or size > 8192:
                self.respond(413, {"success": False, "error": "Invalid request size"})
                return
            body = json.loads(self.rfile.read(size))
            if not isinstance(body, dict):
                raise ValueError("Expected a JSON object")
            if self.path == "/otp/request":
                result = request_otp(body.get("user_id"), body.get("phone_number"), requester_ip)
                self.respond(200, result)
            else:
                result = verify_otp(body.get("user_id"), body.get("phone_number"), body.get("code"),
                                    requester_ip=requester_ip)
                self.respond(200, result)
        except PermissionError as exc:
            self.respond(429, {"success": False, "error": str(exc)})
        except ValueError as exc:
            self.respond(400, {"success": False, "error": str(exc)})
        except RuntimeError:
            self.respond(503, {"success": False, "error": "Could not send verification SMS"})
        except (json.JSONDecodeError, UnicodeDecodeError):
            self.respond(400, {"success": False, "error": "Invalid JSON"})
        except Exception:
            self.respond(500, {"success": False, "error": "Internal server error"})


def main():
    missing = [name for name, value in (("OTP_API_KEY", API_KEY), ("OTP_PEPPER", OTP_PEPPER), ("GATEWAY_URL", GATEWAY_URL), ("GATEWAY_API_KEY", GATEWAY_API_KEY)) if not value]
    if missing:
        raise SystemExit("Set required environment variables: " + ", ".join(missing))
    if OTP_TTL_SECONDS < 60 or OTP_TTL_SECONDS > 900 or MAX_ATTEMPTS < 1 or MAX_ATTEMPTS > 10:
        raise SystemExit("OTP_TTL_SECONDS must be 60..900 and OTP_MAX_ATTEMPTS 1..10")
    if len(API_KEY) < 32 or API_KEY.startswith(("replace-with", "change-me", "changeme")):
        raise SystemExit("OTP_API_KEY must be a unique random secret with at least 32 characters")
    if len(OTP_PEPPER) < 32 or OTP_PEPPER.startswith((b"replace-with", b"change-me", b"changeme")):
        raise SystemExit("OTP_PEPPER must be a different random secret with at least 32 bytes")
    if len(GATEWAY_API_KEY) < 32 or GATEWAY_API_KEY.startswith(("paste-api-key", "replace-with", "change-me")):
        raise SystemExit("GATEWAY_API_KEY must be the Android gateway's unique API key")
    encoded_api_key = API_KEY.encode()
    encoded_gateway_key = GATEWAY_API_KEY.encode()
    if (hmac.compare_digest(encoded_api_key, OTP_PEPPER)
            or hmac.compare_digest(encoded_api_key, encoded_gateway_key)
            or hmac.compare_digest(OTP_PEPPER, encoded_gateway_key)):
        raise SystemExit("OTP_API_KEY, OTP_PEPPER and GATEWAY_API_KEY must be different secrets")
    if min(MAX_PER_PHONE_WINDOW, MAX_PER_IP_WINDOW, MAX_VERIFY_PER_PHONE_WINDOW,
           MAX_VERIFY_PER_IP_WINDOW, MAX_AUTH_FAILURES_PER_MINUTE) < 1:
        raise SystemExit("All OTP and authentication rate limits must be greater than zero")
    if RATE_WINDOW_SECONDS < 60:
        raise SystemExit("OTP_RATE_WINDOW_SECONDS must be at least 60 seconds")
    try:
        parse_gateway_url(GATEWAY_URL)
    except ValueError as exc:
        raise SystemExit(str(exc)) from exc
    database_url = os.environ.get("DATABASE_URL", "")
    if database_url:
        parsed_url = urlsplit(database_url)
        url_host = parsed_url.hostname or ""
        url_sslmode = parse_qs(parsed_url.query).get("sslmode", [DB_SSLMODE])[0]
    else:
        url_host, url_sslmode = DB_HOST, DB_SSLMODE
    if url_host and not is_local_database_host(url_host) and url_sslmode not in ("require", "verify-ca", "verify-full"):
        raise SystemExit("Remote PostgreSQL connections must use DB_SSLMODE=require or stronger")
    connect_db().close()
    print(f"OTP backend listening on 127.0.0.1:{PORT}; use a private network or HTTPS reverse proxy for remote access")
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()


if __name__ == "__main__":
    main()
