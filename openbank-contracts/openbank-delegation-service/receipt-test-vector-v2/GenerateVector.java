// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
//
// Regenerates the ADR-0403 receipt v2 (ES256 + ML-DSA-87) test vector in this directory.
// JDK 25+ only (ML-DSA is built in, JEP 497); no dependencies:
//   java openbank-contracts/openbank-delegation-service/receipt-test-vector-v2/GenerateVector.java
// Keys and signatures come from a SHA1PRNG seeded with a fixed, PUBLIC string, so a rerun on the
// same JDK reproduces the files byte for byte. These are TEST keys: anyone can derive the private
// halves from this file, which is the point of a vector and why no real key set may ever list them.
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.NamedParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

public class GenerateVector {
    static final String ES_KID = "receipt-test-v2-es256-2026-12";
    static final String ML_KID = "receipt-test-v2-mldsa87-2026-12";
    // JCS (RFC 8785) of the v2 body without "signature" / "mlDsaSignature": members sorted, no spaces.
    static final String BODY_JCS = "{\"alg\":\"ES256\",\"approvedAt\":\"2026-12-02T10:15:30Z\","
        + "\"auditRef\":{\"hash\":\"66a114ce56da416851460e7a3812c63d683a120854bed4acd933ea008d3a5e69\","
        + "\"producer\":\"delegation-service\",\"seq\":42},\"grantId\":\"01938a3e-0000-7000-8000-0000000000bb\","
        + "\"kid\":\"" + ES_KID + "\",\"mcpClientId\":\"test-client\",\"mlDsaAlg\":\"ML-DSA-87\","
        + "\"mlDsaKid\":\"" + ML_KID + "\","
        + "\"payloadSha256\":\"74397e624952794a02a2a0832b3c5a777b2e27dce871577c5b4af56815f188ed\","
        + "\"proposalId\":\"01938a3e-0000-7000-8000-0000000000aa\","
        + "\"receiptId\":\"01938a3e-0000-7000-8000-000000000002\",\"type\":\"openbank.mcp.proposal.receipt\",\"v\":2}";
    static final byte[] ML_DSA_87_SPKI_HEADER = HexFormat.of().parseHex("30820a32300b060960864801650304031303820a2100");

    static SecureRandom rng(String label) throws Exception {
        SecureRandom r = SecureRandom.getInstance("SHA1PRNG");
        r.setSeed(("openbank-adr-0403-public-test-seed/" + label).getBytes(StandardCharsets.US_ASCII));
        return r;
    }

    static String b64u(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }

    static byte[] fixed32(BigInteger v) {
        byte[] b = v.toByteArray();
        if (b.length > 32) b = Arrays.copyOfRange(b, b.length - 32, b.length);
        byte[] out = new byte[32];
        System.arraycopy(b, 0, out, 32 - b.length, b.length);
        return out;
    }

    static byte[] derToJose(byte[] der) {
        int i = (der[1] & 0x80) != 0 ? 2 + (der[1] & 0x7f) : 2;
        int rl = der[i + 1]; BigInteger r = new BigInteger(1, Arrays.copyOfRange(der, i + 2, i + 2 + rl)); i += 2 + rl;
        int sl = der[i + 1]; BigInteger s = new BigInteger(1, Arrays.copyOfRange(der, i + 2, i + 2 + sl));
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(fixed32(r)); o.writeBytes(fixed32(s));
        return o.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args.length > 0 ? args[0] : "openbank-contracts/openbank-delegation-service/receipt-test-vector-v2");
        byte[] input = concat("openbank.mcp.proposal.receipt.v2".getBytes(StandardCharsets.US_ASCII), new byte[]{0},
            BODY_JCS.getBytes(StandardCharsets.UTF_8));

        if (input.length > 4096) throw new IllegalStateException("v2 signing input over 4096 bytes");

        KeyPairGenerator ec = KeyPairGenerator.getInstance("EC");
        ec.initialize(new ECGenParameterSpec("secp256r1"), rng("es256-key"));
        KeyPair esKeys = ec.generateKeyPair();
        Signature es = Signature.getInstance("SHA256withECDSA");
        es.initSign(esKeys.getPrivate(), rng("es256-sig"));
        es.update(input);
        byte[] esSig = derToJose(es.sign());

        KeyPairGenerator ml = KeyPairGenerator.getInstance("ML-DSA");
        ml.initialize(new NamedParameterSpec("ML-DSA-87"), rng("mldsa87-key"));
        KeyPair pqKeys = ml.generateKeyPair();
        Signature pq = Signature.getInstance("ML-DSA"); // FIPS 204 pure ML-DSA, empty context
        pq.initSign(pqKeys.getPrivate(), rng("mldsa87-sig"));
        pq.update(input);
        byte[] pqSig = pq.sign();
        byte[] spki = pqKeys.getPublic().getEncoded();
        if (!Arrays.equals(Arrays.copyOf(spki, 22), ML_DSA_87_SPKI_HEADER) || spki.length != 22 + 2592 || pqSig.length != 4627)
            throw new IllegalStateException("unexpected ML-DSA-87 encoding");
        byte[] pqPub = Arrays.copyOfRange(spki, 22, spki.length);

        // The tampered twin: ES256 half untouched and valid, one bit of the ML-DSA half flipped.
        byte[] badPq = pqSig.clone();
        badPq[100] ^= 0x01;

        ECPublicKey ep = (ECPublicKey) esKeys.getPublic();
        String keys = "{\n  \"keys\": [\n"
            + "    {\n      \"kty\": \"EC\",\n      \"crv\": \"P-256\",\n      \"kid\": \"" + ES_KID + "\",\n      \"alg\": \"ES256\",\n"
            + "      \"use\": \"sig\",\n      \"receiptVersion\": 2,\n      \"x\": \"" + b64u(fixed32(ep.getW().getAffineX())) + "\",\n"
            + "      \"y\": \"" + b64u(fixed32(ep.getW().getAffineY())) + "\",\n"
            + "      \"notBefore\": \"2026-12-01T00:00:00Z\",\n      \"notAfter\": \"2027-12-01T00:00:00Z\"\n    },\n"
            + "    {\n      \"kid\": \"" + ML_KID + "\",\n      \"alg\": \"ML-DSA-87\",\n"
            + "      \"use\": \"sig\",\n      \"publicKey\": \"" + b64u(pqPub) + "\",\n"
            + "      \"notBefore\": \"2026-12-01T00:00:00Z\",\n      \"notAfter\": \"2027-12-01T00:00:00Z\"\n    }\n  ],\n"
            // v1 receipts verify only under unmarked keys ending at or before this instant (ADR-0403 D2).
            + "  \"v2CutoverAt\": \"2027-12-01T00:00:00Z\"\n}\n";
        Files.writeString(dir.resolve("receipt-keys.json"), keys);
        Files.writeString(dir.resolve("receipt.json"), published(esSig, pqSig));
        Files.writeString(dir.resolve("receipt.ml-dsa-tampered.json"), published(esSig, badPq));
        Files.writeString(dir.resolve("signing-input.txt"), HexFormat.of().formatHex(input) + "\n");
    }

    static String published(byte[] esSig, byte[] pqSig) {
        // Insert the two signature members at their JCS positions: "mlDsaKid" < "mlDsaSignature" <
        // "payloadSha256", and "receiptId" < "signature" < "type".
        String s = BODY_JCS.replace(",\"payloadSha256\"", ",\"mlDsaSignature\":\"" + b64u(pqSig) + "\",\"payloadSha256\"");
        return s.replace(",\"type\"", ",\"signature\":\"" + b64u(esSig) + "\",\"type\"") + "\n";
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.writeBytes(p);
        return o.toByteArray();
    }
}
