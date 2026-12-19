"""Local self-signed certificate helper for Phase 1 mobile browser HTTPS."""

from __future__ import annotations

import datetime
import ipaddress
import os
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID


def default_cert_dir() -> Path:
    appdata = os.environ.get("APPDATA")
    if appdata:
        return Path(appdata) / "AirRemote" / "certs"
    return Path.home() / ".air_remote" / "certs"


def ensure_local_https_cert(
    lan_ips: list[str],
    cert_dir: Path | None = None,
) -> tuple[Path, Path]:
    """Generate a local self-signed cert valid for current LAN IPs (for Web prototype gyroscope)."""
    target_dir = cert_dir or default_cert_dir()
    target_dir.mkdir(parents=True, exist_ok=True)
    cert_path = target_dir / "local_web.crt"
    key_path = target_dir / "local_web.key"
    meta_path = target_dir / "local_web.ips"

    ips_key = ",".join(sorted(set(lan_ips + ["127.0.0.1"])))
    if (
        cert_path.exists()
        and key_path.exists()
        and meta_path.exists()
        and meta_path.read_text(encoding="utf-8").strip() == ips_key
    ):
        return cert_path, key_path

    private_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    subject = issuer = x509.Name(
        [
            x509.NameAttribute(NameOID.COMMON_NAME, "AirRemote Local Web Prototype"),
        ]
    )

    san_entries: list[x509.GeneralName] = [
        x509.DNSName("localhost"),
        x509.IPAddress(ipaddress.ip_address("127.0.0.1")),
    ]
    for ip_str in sorted(set(lan_ips)):
        try:
            san_entries.append(x509.IPAddress(ipaddress.ip_address(ip_str)))
        except ValueError:
            continue

    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(private_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=365))
        .add_extension(x509.SubjectAlternativeName(san_entries), critical=False)
        .sign(private_key, hashes.SHA256())
    )

    key_path.write_bytes(
        private_key.private_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PrivateFormat.TraditionalOpenSSL,
            encryption_algorithm=serialization.NoEncryption(),
        )
    )
    cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    meta_path.write_text(ips_key, encoding="utf-8")
    return cert_path, key_path
