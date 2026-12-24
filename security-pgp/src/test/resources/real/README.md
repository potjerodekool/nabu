Real files for `PgpVerifierTest`: five small jars from Maven Central, their detached signatures (`.jar.asc`, as Central serves them) and the public key
(`*.key.asc`, as `keyserver.ubuntu.com` returned it on 2026-12-24 for the key id of the signature). They are test data, not part of Nabu.

| File | What it covers | Licence of the jar |
|---|---|---|
| jspecify-1.0.0 | RSA, signed by the primary key | Apache-2.0 |
| jul-to-slf4j-2.0.18 | ECDSA | MIT |
| android-json-0.0.20131108.vaadin1 | DSA | Apache-2.0 |
| commons-logging-1.3.6 | legacy EdDSA | Apache-2.0 |
| hamcrest-3.0 | a key that had expired, as published, when it signed (August 2024) | BSD-3-Clause |

The fingerprints that the tests pin are those of the primary keys; they are not an endorsement of the keys.
