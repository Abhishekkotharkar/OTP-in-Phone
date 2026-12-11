import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import patch

import server

class OtpBackendTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.db = Path(self.temp.name) / "otp.sqlite3"
        self.env = patch.multiple(server, DB_PATH=str(self.db), DB_HOST="", OTP_PEPPER=b"test-only-pepper-with-enough-entropy")
        self.env.start()
        server.connect_db().close()
        self.deliveries = []

    def tearDown(self):
        self.env.stop()
        self.temp.cleanup()

    def deliver(self, phone, message):
        self.deliveries.append((phone, message))
        return len(self.deliveries)

    def request(self, user="user-1", phone="+14155550123", ip="127.0.0.1", now=100000):
        return server.request_otp(user, phone, ip, self.deliver, now)

    def code_from_sms(self):
        import re
        return re.search(r"code is ([0-9]{6})", self.deliveries[-1][1]).group(1)

    def test_request_stores_only_digest_and_never_returns_code(self):
        result = self.request()
        self.assertTrue(result["success"])
        self.assertNotIn("code", result)
        self.assertEqual(1, result["sms_id"])
        db = server.connect_db()
        try:
            row = db.execute("SELECT * FROM otp_challenges").fetchone()
            self.assertNotIn(self.code_from_sms(), row["otp_hmac"])
            self.assertEqual("active", row["state"])
            self.assertEqual(100300, row["expires_at"])
        finally:
            db.close()

    def test_code_is_one_time_bound_to_user_and_phone(self):
        self.request()
        code = self.code_from_sms()
        self.assertFalse(server.verify_otp("other-user", "+14155550123", code, 100001)["verified"])
        self.assertFalse(server.verify_otp("user-1", "+14155550124", code, 100001)["verified"])
        self.assertTrue(server.verify_otp("user-1", "+14155550123", code, 100001)["verified"])
        self.assertFalse(server.verify_otp("user-1", "+14155550123", code, 100002)["verified"])

    def test_expiry_and_attempt_limit(self):
        self.request(now=100000)
        code = self.code_from_sms()
        self.assertFalse(server.verify_otp("user-1", "+14155550123", code, 100301)["verified"])
        self.request(now=200000)
        for now in range(200001, 200006):
            result = server.verify_otp("user-1", "+14155550123", "000000", now)
        self.assertFalse(result["verified"])
        db = server.connect_db()
        try:
            self.assertEqual("locked", db.execute("SELECT state FROM otp_challenges ORDER BY created_at DESC LIMIT 1").fetchone()["state"])
        finally:
            db.close()

    def test_failed_sms_invalidates_pending_code(self):
        def fail(phone, message):
            raise RuntimeError("gateway down")
        with self.assertRaises(RuntimeError):
            server.request_otp("user-1", "+14155550123", "ip", fail, 100000)
        db = server.connect_db()
        try:
            self.assertEqual("failed", db.execute("SELECT state FROM otp_challenges").fetchone()["state"])
        finally:
            db.close()

    def test_phone_and_ip_request_limits(self):
        for i in range(server.MAX_PER_PHONE_WINDOW):
            self.request(user=f"user-{i}", now=100000+i)
        with self.assertRaises(PermissionError):
            self.request(user="new-user", now=100004)

    def test_verification_is_rate_limited_across_challenges(self):
        with patch.object(server, "MAX_VERIFY_PER_PHONE_WINDOW", 2), \
             patch.object(server, "MAX_VERIFY_PER_IP_WINDOW", 10):
            self.request(now=100000)
            for now in (100001, 100002):
                self.assertFalse(server.verify_otp("user-1", "+14155550123", "000000",
                                                    now=now, requester_ip="198.51.100.4")["verified"])
            with self.assertRaises(PermissionError):
                server.verify_otp("user-1", "+14155550123", self.code_from_sms(),
                                  now=100003, requester_ip="198.51.100.4")

    def test_auth_failure_limiter_resets_and_caps_attempts(self):
        limiter = server.WindowRateLimiter()
        self.assertTrue(limiter.allow("client", 2, 60, now=0))
        self.assertTrue(limiter.allow("client", 2, 60, now=1))
        self.assertFalse(limiter.allow("client", 2, 60, now=2))
        self.assertTrue(limiter.allow("client", 2, 60, now=61))

    def test_code_can_only_be_consumed_once_under_concurrency(self):
        self.request()
        code = self.code_from_sms()
        with ThreadPoolExecutor(max_workers=2) as workers:
            results = list(workers.map(
                lambda _: server.verify_otp("user-1", "+14155550123", code, 100001,
                                             requester_ip="198.51.100.8"),
                range(2),
            ))
        self.assertEqual(1, sum(result["verified"] for result in results))


    def test_digest_is_keyed_and_sensitive_message_is_requested(self):
        self.request()
        self.assertTrue(self.deliveries[-1][1].startswith("Your verification code is "))
        self.assertNotIn("sensitive", self.deliveries[-1][1])
        expected = server.challenge_digest("id", "user-1", "+14155550123", "123456")
        with patch.object(server, "OTP_PEPPER", b"a-different-pepper"):
            actual = server.challenge_digest("id", "user-1", "+14155550123", "123456")
        self.assertNotEqual(expected, actual)

    def test_rejects_non_e164_phone(self):
        with self.assertRaises(ValueError):
            self.request(phone="14155550123")

    def test_gateway_url_allows_http_or_https_base_only(self):
        parsed, port = server.parse_gateway_url("https://gateway.example:8443")
        self.assertEqual("https", parsed.scheme)
        self.assertEqual(8443, port)
        parsed, port = server.parse_gateway_url("http://192.168.1.38:8080/")
        self.assertEqual("192.168.1.38", parsed.hostname)
        self.assertEqual(8080, port)
        for value in (
            "file:///etc/passwd",
            "ftp://gateway.example",
            "http://user:pass@gateway.example",
            "http://gateway.example/path",
            "http://gateway.example/?api_key=secret",
        ):
            with self.subTest(value=value), self.assertRaises(ValueError):
                server.parse_gateway_url(value)

if __name__ == "__main__":
    unittest.main()
