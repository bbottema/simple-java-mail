# Purpose-built mail fixtures

The comparison uses `codex/10.0.0` at `c98940b90`, JDK 17.0.20, the main-module Maven reactor with `-am`, and the workstation's shared Maven repository. The isolated checkout used the local Demo fixture input. Full reactor and platform verification belong to CI.

| Previous fixture use | Retained observation |
| --- | --- |
| Wiser envelope override and async send | Actual SMTP recipient and bounce address, visible To and From, Reply-To fallback, accepted async receipt, generated Message-ID and delivery date |
| Wiser multipart cancellation | Mixed, related and alternative MIME parts, calendar method and payload, three attachment occurrences, inferred versus explicit filenames, two distinct inline CIDs, encodings and decoded bytes |
| Wiser headers, receipts and fixed metadata | Ordered repeated values, user and template precedence, separate receipt destinations, caller-supplied ID and date on the wire and after import |
| Outlook delivery, signing, encryption and replies | Real archive bytes, sender suppression on resend, retained headers and resource data, signature status, signer and digest, envelope type, decryption, ignored defaults, reply-all and single-recipient threading |
| Delivery, validation and governance | Actual proxy and callback boundaries, previous validation inputs and error assertions, distinct receipt fallback sources, independent default and override data, and pre-encoded attachment metadata |
| MIME conversion, copying and equality | Actual encoded exports and reimports, parsed CIDs and filenames, cleared fields, copied resource occurrences, scoped property-file defaults, and an attachment-only forwarded message |
| Previous private-field workaround | The legacy snapshot test constructs and verifies its deliberately shared list before serialization. SMTP comparisons inspect the received object directly. |

The 115 baseline cases and 116 candidate cases across 24 classes passed. Forwarded-message equality now has a dedicated case. The live Wiser class ran all 20 cases in both versions, and both fresh-parent module-availability tests executed. All 13,776 previously hit application JaCoCo probes remained covered in the focused comparison, with four additional hits. The 58 recorded configuration witness rows matched.

Both versions caught four isolated faults through their intended assertions. These discarded an envelope override, replaced earlier values of a repeated header, omitted the second inline MIME resource, and reported a verified signature as unverified. Each fault had a passing neighboring control.

An independent classloader counted zero binary fixture reads for plain status updates, one image read across repeated multipart requests and one archive read across repeated Outlook requests. Editing one draft or its returned image bytes left subsequent requests intact.

The tested source fingerprints and delivery checks are in `tested-source-manifest.json` and `delivery.json`. The latter records comparison of the existing index, unrelated working files, nested checkout and resource inputs immediately before and after delivery.
