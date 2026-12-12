"""Run by RuntimeDeviceTest inside the app's packaged Python, not on the host.

The Android wheels of cryptography are linked to whichever OpenSSL Chaquopy
ships, so host tests cannot show that pairing and Noise still work after an
OpenSSL change.
"""
import base64
import hashlib
import json
import ssl

# Same fingerprint as scripts/check_apk.py; here it checks what Python loads.
EMSIGN_ECC_G3 = "86a1ecba089c4a8d3bbe2734c612ba341d813e043cf9e8a862cd5c57a36bbe6b"


def unb64(text):
    return base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))


def check_pairing(vectors_json):
    """Upstream's known-answer vector through the real setup session."""
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    from musegadget.pairing import PairingSession

    vector = next(v for v in json.loads(vectors_json)["vectors"] if v["name"] == "community_app_v5")
    key = ec.derive_private_key(int(vector["device_private_scalar_hex"], 16), ec.SECP256R1())
    point = key.public_key().public_bytes(
        serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
    assert point == unb64(vector["device_pub"]), "P-256 public key"
    session = PairingSession(
        node_id=vector["node_id"], device_id=vector["device_id"], mac=vector["mac"],
        firmware_version=vector["firmware_version"], sdk_token=None,
        generate_key=lambda: key, random_bytes=lambda size: unb64(vector["device_nonce"]),
    )
    session.handle_hello({
        "action": "pairing_client_hello", "version": 5, "pairing_auth": "none",
        "pairing_policy": "confirm_app", "mobile_pub": vector["mobile_pub"],
        "mobile_nonce": vector["mobile_nonce"],
    })
    command = json.loads(session.decrypt({
        "action": "pairing_encrypted", "session_id": vector["session_id"], "counter": "0",
        "ciphertext": vector["client_finished_ciphertext"], "tag": vector["client_finished_tag"],
    }))
    generation = session.handle_client_finished(command)
    assert generation, "pairing confirmation"
    # Open the device's reply as the phone would, with the vector's own key.
    reply = session.encrypt_status("pairing_confirmed", generation)
    counter = int(reply["counter"])
    plain = AESGCM(bytes.fromhex(vector["mobile_rx_key_hex"])).decrypt(
        bytes([1, 0, 0, 0]) + counter.to_bytes(8, "big"),
        unb64(reply["ciphertext"]) + unb64(reply["tag"]),
        f"hatch-link ble setup v1|{vector['session_id']}|d2m|{counter}".encode(),
    )
    assert b"pairing_confirmed" in plain, "encrypted setup reply"


def check_noise():
    """A full Noise XX handshake, then traffic both ways and a tampered record."""
    from musegadget.noise.noise_xx import NoiseXXInitiator, NoiseXXResponder

    device, server = NoiseXXInitiator(), NoiseXXResponder()
    device.initialize()
    server.initialize()
    device.read_message2(server.read_message1_and_write_message2(device.write_message1()))
    server.read_message3(device.write_message3())
    assert device.handshake_hash() == server.handshake_hash(), "handshake hash"
    device_send, device_recv = device.split()
    server_send, server_recv = server.split()
    for size in (0, 1, 60000):
        data = bytes(size)
        assert server_recv.decrypt_with_ad(b"", device_send.encrypt_with_ad(b"", data)) == data
        assert device_recv.decrypt_with_ad(b"", server_send.encrypt_with_ad(b"", data)) == data
    sealed = bytearray(device_send.encrypt_with_ad(b"", b"command"))
    sealed[0] ^= 1
    try:
        server_recv.decrypt_with_ad(b"", bytes(sealed))
    except Exception:
        return
    raise AssertionError("a tampered Noise record was accepted")


def check_trust_store():
    """The roots Python actually loads, including after an in-place update."""
    roots = ssl.create_default_context().get_ca_certs(binary_form=True)
    assert len(roots) > 50, f"only {len(roots)} roots loaded"
    assert EMSIGN_ECC_G3 not in {hashlib.sha256(root).hexdigest() for root in roots}, \
        "Python still trusts emSign ECC Root CA - G3"


def check_tls(host):
    import socket
    with socket.create_connection((host, 443), 15) as plain:
        with ssl.create_default_context().wrap_socket(plain, server_hostname=host) as secure:
            assert secure.getpeercert(), "no verified certificate"
