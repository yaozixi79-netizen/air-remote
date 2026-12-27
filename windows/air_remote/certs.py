"""Persistent per-machine TLS identity (Host CA + IP-SAN leaf certificate) for WSS."""

from __future__ import annotations

import datetime
import ipaddress
import os
from dataclasses import dataclass
from pathlib import Path

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

CA_VALIDITY_DAYS = 3650
LEAF_VALIDITY_DAYS = 365
RENEW_MARGIN_DAYS = 30


@dataclass(frozen=True)
class HostTlsIdentity:
    host_id: str
    ca_cert_path: Path
    ca_key_path: Path
    server_cert_path: Path
    server_key_path: Path
    fullchain_path: Path
    fingerprint_sha256: str
    short_fingerprint: str
    formatted_fingerprint: str
    san_ips: tuple[str, ...]


def default_cert_dir() -> Path:
    appdata = os.environ.get("APPDATA")
    if appdata:
        return Path(appdata) / "AirRemote" / "certs"
    return Path.home() / ".air_remote" / "certs"


def format_short_fingerprint(fingerprint_hex: str) -> str:
    clean = fingerprint_hex.strip().upper().replace(":", "").replace("-", "").replace(" ", "")
    head = clean[:16]
    return "-".join(head[i : i + 4] for i in range(0, len(head), 4))


def format_full_fingerprint(fingerprint_hex: str) -> str:
    clean = fingerprint_hex.strip().upper().replace(":", "").replace("-", "").replace(" ", "")
    groups = [clean[i : i + 4] for i in range(0, len(clean), 4)]
    if len(groups) > 8:
        return "-".join(groups[:8]) + "\n" + "-".join(groups[8:])
    return "-".join(groups)


def certificate_fingerprint_sha256(cert: x509.Certificate) -> str:
    return cert.fingerprint(hashes.SHA256()).hex().upper()


def _cert_not_valid_after_utc(cert: x509.Certificate) -> datetime.datetime:
    dt = getattr(cert, "not_valid_after_utc", None)
    if dt is not None:
        return dt
    return cert.not_valid_after.replace(tzinfo=datetime.timezone.utc)


def _cert_not_valid_before_utc(cert: x509.Certificate) -> datetime.datetime:
    dt = getattr(cert, "not_valid_before_utc", None)
    if dt is not None:
        return dt
    return cert.not_valid_before.replace(tzinfo=datetime.timezone.utc)


def _normalize_san_ips(lan_ips: list[str]) -> list[str]:
    result: list[str] = []
    seen: set[str] = set()
    for raw in ["127.0.0.1", "::1", *lan_ips]:
        try:
            normalized = str(ipaddress.ip_address(raw.strip()))
        except ValueError:
            continue
        if normalized not in seen:
            seen.add(normalized)
            result.append(normalized)
    return sorted(result)


def _load_valid_ca(
    ca_cert_path: Path,
    ca_key_path: Path,
    now: datetime.datetime,
) -> tuple[x509.Certificate, rsa.RSAPrivateKey] | None:
    if not ca_cert_path.exists() or not ca_key_path.exists():
        return None
    try:
        ca_cert = x509.load_pem_x509_certificate(ca_cert_path.read_bytes())
        ca_key = serialization.load_pem_private_key(ca_key_path.read_bytes(), password=None)
        if not isinstance(ca_key, rsa.RSAPrivateKey):
            return None
        if ca_cert.public_key().public_numbers() != ca_key.public_key().public_numbers():
            return None
        bc = ca_cert.extensions.get_extension_for_class(x509.BasicConstraints).value
        if not bc.ca:
            return None
        if now < _cert_not_valid_before_utc(ca_cert):
            return None
        if _cert_not_valid_after_utc(ca_cert) <= now + datetime.timedelta(days=RENEW_MARGIN_DAYS):
            return None
        return ca_cert, ca_key
    except Exception:
        return None


def _create_persistent_ca(
    host_id: str,
    ca_cert_path: Path,
    ca_key_path: Path,
    now: datetime.datetime,
) -> tuple[x509.Certificate, rsa.RSAPrivateKey]:
    ca_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    subject = issuer = x509.Name(
        [
            x509.NameAttribute(NameOID.ORGANIZATION_NAME, "AirRemote"),
            x509.NameAttribute(NameOID.COMMON_NAME, f"AirRemote Host CA ({host_id})"),
        ]
    )
    ski = x509.SubjectKeyIdentifier.from_public_key(ca_key.public_key())
    ca_cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(ca_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=CA_VALIDITY_DAYS))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=False,
                content_commitment=False,
                key_encipherment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=True,
                crl_sign=True,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(ski, critical=False)
        .add_extension(
            x509.AuthorityKeyIdentifier.from_issuer_subject_key_identifier(ski),
            critical=False,
        )
        .sign(ca_key, hashes.SHA256())
    )

    ca_key_path.write_bytes(
        ca_key.private_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PrivateFormat.TraditionalOpenSSL,
            encryption_algorithm=serialization.NoEncryption(),
        )
    )
    ca_cert_path.write_bytes(ca_cert.public_bytes(serialization.Encoding.PEM))
    return ca_cert, ca_key


def _leaf_matches(
    server_cert_path: Path,
    server_key_path: Path,
    fullchain_path: Path,
    ca_cert: x509.Certificate,
    expected_ips: list[str],
    expected_dns: set[str],
    now: datetime.datetime,
) -> bool:
    if not (server_cert_path.exists() and server_key_path.exists() and fullchain_path.exists()):
        return False
    try:
        leaf = x509.load_pem_x509_certificate(server_cert_path.read_bytes())
        leaf_key = serialization.load_pem_private_key(server_key_path.read_bytes(), password=None)
        if not isinstance(leaf_key, rsa.RSAPrivateKey):
            return False
        if leaf.public_key().public_numbers() != leaf_key.public_key().public_numbers():
            return False
        if now < _cert_not_valid_before_utc(leaf):
            return False
        if _cert_not_valid_after_utc(leaf) <= now + datetime.timedelta(days=RENEW_MARGIN_DAYS):
            return False
        ca_pub = ca_cert.public_key()
        assert isinstance(ca_pub, rsa.RSAPublicKey)
        ca_pub.verify(
            leaf.signature,
            leaf.tbs_certificate_bytes,
            padding.PKCS1v15(),
            leaf.signature_hash_algorithm,
        )
        san = leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
        present_ips = {str(ip) for ip in san.get_values_for_type(x509.IPAddress)}
        present_dns = set(san.get_values_for_type(x509.DNSName))
        if not set(expected_ips).issubset(present_ips):
            return False
        if not expected_dns.issubset(present_dns):
            return False
        expected_chain = leaf.public_bytes(serialization.Encoding.PEM) + ca_cert.public_bytes(
            serialization.Encoding.PEM
        )
        return fullchain_path.read_bytes() == expected_chain
    except (InvalidSignature, Exception):
        return False


def _issue_leaf_cert(
    host_id: str,
    ca_cert: x509.Certificate,
    ca_key: rsa.RSAPrivateKey,
    san_ips: list[str],
    server_cert_path: Path,
    server_key_path: Path,
    fullchain_path: Path,
    now: datetime.datetime,
) -> None:
    server_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    subject = x509.Name(
        [
            x509.NameAttribute(NameOID.ORGANIZATION_NAME, "AirRemote"),
            x509.NameAttribute(NameOID.COMMON_NAME, f"AirRemote Host ({host_id})"),
        ]
    )

    san_entries: list[x509.GeneralName] = [
        x509.DNSName("localhost"),
        x509.DNSName(f"{host_id}.airremote.local"),
    ]
    for ip_str in san_ips:
        san_entries.append(x509.IPAddress(ipaddress.ip_address(ip_str)))

    ca_ski = ca_cert.extensions.get_extension_for_class(x509.SubjectKeyIdentifier).value
    leaf_cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(ca_cert.subject)
        .public_key(server_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=LEAF_VALIDITY_DAYS))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                content_commitment=False,
                key_encipherment=True,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=False,
                crl_sign=False,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(
            x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]),
            critical=False,
        )
        .add_extension(x509.SubjectAlternativeName(san_entries), critical=False)
        .add_extension(
            x509.SubjectKeyIdentifier.from_public_key(server_key.public_key()),
            critical=False,
        )
        .add_extension(
            x509.AuthorityKeyIdentifier.from_issuer_subject_key_identifier(ca_ski),
            critical=False,
        )
        .sign(ca_key, hashes.SHA256())
    )

    leaf_pem = leaf_cert.public_bytes(serialization.Encoding.PEM)
    ca_pem = ca_cert.public_bytes(serialization.Encoding.PEM)

    server_key_path.write_bytes(
        server_key.private_bytes(
            encoding=serialization.Encoding.PEM,
            format=serialization.PrivateFormat.TraditionalOpenSSL,
            encryption_algorithm=serialization.NoEncryption(),
        )
    )
    server_cert_path.write_bytes(leaf_pem)
    fullchain_path.write_bytes(leaf_pem + ca_pem)


def ensure_host_tls_identity(
    host_id: str,
    lan_ips: list[str],
    cert_dir: Path | None = None,
) -> HostTlsIdentity:
    """Ensure a persistent per-machine Host CA and a current IP-SAN leaf certificate."""
    target_dir = cert_dir or default_cert_dir()
    target_dir.mkdir(parents=True, exist_ok=True)

    ca_cert_path = target_dir / "host_ca.crt"
    ca_key_path = target_dir / "host_ca.key"
    server_cert_path = target_dir / "server.crt"
    server_key_path = target_dir / "server.key"
    fullchain_path = target_dir / "server_fullchain.crt"

    now = datetime.datetime.now(datetime.timezone.utc)
    loaded = _load_valid_ca(ca_cert_path, ca_key_path, now)
    if loaded is None:
        ca_cert, ca_key = _create_persistent_ca(host_id, ca_cert_path, ca_key_path, now)
    else:
        ca_cert, ca_key = loaded

    san_ips = _normalize_san_ips(lan_ips)
    expected_dns = {"localhost", f"{host_id}.airremote.local"}
    if not _leaf_matches(
        server_cert_path=server_cert_path,
        server_key_path=server_key_path,
        fullchain_path=fullchain_path,
        ca_cert=ca_cert,
        expected_ips=san_ips,
        expected_dns=expected_dns,
        now=now,
    ):
        _issue_leaf_cert(
            host_id=host_id,
            ca_cert=ca_cert,
            ca_key=ca_key,
            san_ips=san_ips,
            server_cert_path=server_cert_path,
            server_key_path=server_key_path,
            fullchain_path=fullchain_path,
            now=now,
        )

    fp = certificate_fingerprint_sha256(ca_cert)
    return HostTlsIdentity(
        host_id=host_id,
        ca_cert_path=ca_cert_path,
        ca_key_path=ca_key_path,
        server_cert_path=server_cert_path,
        server_key_path=server_key_path,
        fullchain_path=fullchain_path,
        fingerprint_sha256=fp,
        short_fingerprint=format_short_fingerprint(fp),
        formatted_fingerprint=format_full_fingerprint(fp),
        san_ips=tuple(san_ips),
    )
