# Local ClamAV test database

`openbank-test.ndb` contains two harmless signatures. The original short marker
is available for scanner fixtures. The EICAR test signature also matches the
marker embedded in PDFs by `PartyDocumentMalwareE2eIT`.

Load this file into an isolated clamd database directory. Confirm a clean
document returns `OK` and the standard EICAR test file returns `FOUND` before
pointing the HTTP integration test at its loopback listener. Replace the port
with the one assigned to your isolated scanner.

```sh
CLAMAV_TEST_HOST=127.0.0.1 CLAMAV_TEST_PORT=3310 \
  ./gradlew :openbank-party-service:test --tests \
  com.openbank.party.integration.PartyDocumentMalwareE2eIT
```

This fixture is only for local tests. Production readiness still requires a
fresh official signature database.
