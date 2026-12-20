#!/usr/bin/env python3
"""Verify APK Signature Scheme v2 (and report v3 presence) in pure Python.

Usage: python3 verify_v2.py <apk> [<apk> ...]
Per APK Signing Scheme v2 spec: every "length-prefixed sequence of
length-prefixed entries" is [u32 total_len][entry: [u32 len][content] ...]
with NO entry count field.
"""
import base64
import hashlib
import struct
import sys
import zipfile


def u32(b, o):
    return struct.unpack_from('<I', b, o)[0]


def u64(b, o):
    return struct.unpack_from('<Q', b, o)[0]


def lp(b, o):
    """length-prefixed bytes -> (data, next_offset)"""
    n = u32(b, o)
    return b[o + 4:o + 4 + n], o + 4 + n


def find_eocd(data):
    idx = data.rfind(b'PK\x05\x06')
    if idx < 0:
        raise ValueError('no EOCD')
    return idx


def find_signing_block(data):
    eocd = find_eocd(data)
    cd_off = u32(data, eocd + 16)
    if cd_off < 32 or data[cd_off - 16:cd_off] != b'APK Sig Block 42':
        return None, None, None, eocd
    size2 = u64(data, cd_off - 24)
    block_start = cd_off - size2 - 8
    ids = {}
    off = block_start + 8
    while off < cd_off - 24:
        pair_len = u64(data, off)
        if pair_len < 4:
            break
        pid = u32(data, off + 8)
        ids[pid] = data[off + 12:off + 8 + pair_len]
        off += 8 + pair_len
    return block_start, cd_off, ids, eocd


def compute_v2_digest(data, block_start, block_end, eocd_off):
    """CHUNKED_SHA256 over the three file sections per spec."""
    sec1 = data[:block_start]
    sec2 = data[block_end:eocd_off]
    eocd = bytearray(data[eocd_off:])
    struct.pack_into('<I', eocd, 16, block_start)  # patch CD offset -> block start
    sec3 = bytes(eocd)
    chunks = []
    for sec in (sec1, sec2, sec3):
        for i in range(0, len(sec), 1048576):
            chunks.append(sec[i:i + 1048576])
    if not chunks:
        chunks = [b'']
    ds = [hashlib.sha256(b'\xa5' + struct.pack('<I', len(c)) + c).digest() for c in chunks]
    return hashlib.sha256(b'\x5a' + struct.pack('<I', len(chunks)) + b''.join(ds)).digest()


# --- minimal DER: extract RSA (n, e) from X509 cert -----------------------
def der_len(b, o):
    n = b[o]
    o += 1
    if n & 0x80:
        k = n & 0x7f
        n = int.from_bytes(b[o:o + k], 'big')
        o += k
    return n, o


def rsa_pub_from_cert(cert):
    i = cert.find(bytes.fromhex('2a864886f70d010101'))  # RSA OID
    if i < 0:
        return None
    p = i + 9
    if cert[p] == 0x05:  # NULL
        _, p = der_len(cert, p + 1)
    if cert[p] != 0x03:  # BIT STRING
        return None
    ln, q = der_len(cert, p + 1)
    assert cert[q] == 0x00
    q += 1
    # SEQUENCE { INTEGER n, INTEGER e }
    _, r = der_len(cert, q + 1)
    n_len, r2 = der_len(cert, r + 1)
    n = int.from_bytes(cert[r2:r2 + n_len], 'big')
    e_len, r4 = der_len(cert, r2 + n_len + 1)
    e = int.from_bytes(cert[r2 + n_len + 2: r2 + n_len + 2 + e_len], 'big')
    return n, e


DIGEST_INFO_SHA256 = bytes.fromhex('3031300d060960864801650304020105000420')


def rsa_pkcs1_verify(sig, n, e, digest):
    k = (n.bit_length() + 7) // 8
    if len(sig) != k:
        return False
    em = pow(int.from_bytes(sig, 'big'), e, n).to_bytes(k, 'big')
    di = DIGEST_INFO_SHA256 + digest
    if em[0] != 0x00 or em[1] != 0x01:
        return False
    idx = 2
    while idx < len(em) and em[idx] == 0xFF:
        idx += 1
    if idx < 10 or idx >= len(em) or em[idx] != 0x00:
        return False
    return em[idx + 1:] == di


def verify_v2(apk_path):
    print(f'=== {apk_path.split("/")[-1]} ===')
    with open(apk_path, 'rb') as f:
        data = f.read()
    bs, be, ids, eocd = find_signing_block(data)
    if bs is None:
        print('  NO APK Signing Block (v2 absent)')
        return
    print(f'  signing block [{bs},{be}) size={be-bs}; ids: {[hex(i) for i in ids]}')
    has_v3 = 0xf05368c0 in ids
    print(f'  v3 block (0xf05368c0): {"PRESENT" if has_v3 else "absent"}')
    if 0x7109871a not in ids:
        print('  no v2 signature block')
        return
    blk = ids[0x7109871a]
    signers_seq, _ = lp(blk, 0)
    p = 0
    si = 0
    while p < len(signers_seq):
        signer, p = lp(signers_seq, p)
        signed_data, q = lp(signer, 0)
        signatures, q2 = lp(signer, q)
        pubkey, _q3 = lp(signer, q2)

        digests_seq, r = lp(signed_data, 0)
        expected = None
        rp = 0
        while rp < len(digests_seq):
            d_entry, rp = lp(digests_seq, rp)
            alg = u32(d_entry, 0)
            dval, _ = lp(d_entry, 4)
            print(f'  signer[{si}] digest alg={hex(alg)} len={len(dval)}')
            if alg == 0x0103:
                expected = dval
                computed = compute_v2_digest(data, bs, be, eocd)
                print(f'    expected={expected.hex()[:24]}..  computed={computed.hex()[:24]}..  MATCH={expected==computed}')
        certs_seq, r2 = lp(signed_data, r)
        cp = 0
        while cp < len(certs_seq):
            cert, cp = lp(certs_seq, cp)
            print(f'  signer[{si}] v2 cert sha256={hashlib.sha256(cert).hexdigest()}')
            if expected is not None:
                sp = 0
                while sp < len(signatures):
                    s_entry, sp = lp(signatures, sp)
                    salg = u32(s_entry, 0)
                    sig, _ = lp(s_entry, 4)
                    ne = rsa_pub_from_cert(cert)
                    # v2 signature signs the SIGNED DATA blob (digests+certs+attrs), not the content digest
                    ok = rsa_pkcs1_verify(sig, ne[0], ne[1], hashlib.sha256(signed_data).digest()) if ne else False
                    print(f'  signer[{si}] sig alg={hex(salg)} RSA-PKCS1v1.5-SHA256 VERIFY={ok}')
        attrs_seq, r3 = lp(signed_data, r2)
        print(f'  signer[{si}] attrs seq len={len(attrs_seq)}')
        si += 1


if __name__ == '__main__':
    for a in sys.argv[1:]:
        try:
            verify_v2(a)
        except Exception as ex:
            print(f'  ERROR: {type(ex).__name__}: {ex}')
        print()
