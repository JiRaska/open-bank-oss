# Recovering a saved style draft after sign-in

If a maker's session expires between save and submit, sign in again from the style
editor as the same operator. In this tab the editor keeps only the saved draft ID
under a key derived from the issuer, subject and persona. A different operator,
issuer or persona cannot inherit that reference. Successful submission removes it.
With missing identity, the editor cannot recover a saved reference. References
from older versions are discarded. After signing in again, you can enter your
previously recorded ID in **Existing saved draft ID** if the tab changed or
storage is disabled. Typed IDs are not saved. Submit sends that saved version;
it does not save the current form or publish anything. Recovered draft content is
not loaded in this view and must not be inferred from the current published style.

Saving a draft and submitting it also require the same operator in the editor and
the server session. After switching accounts or realms in another tab, sign in
again with the original account before continuing. These checks do not prove
ownership of a manually entered ID. Use only a reference you recorded yourself.

Treat `IN_REVIEW` as confirmed only after a successful service response and verify
the version and ID. A separate authorized bank approver must verify the draft's
persona and saved content before using the governed publication flow. Technical
review by an agent does not constitute that approval. Never repair workflow state
with a direct database update or impersonate another approver.

## Lost confirmation or conflicting submission

A timeout or server error can occur after the service commits. Treat every 5xx
response to a save or submit as an unconfirmed outcome, even when the response
contains an error body. **Back to editor** restores the
current view without repeating the request. Before another save, ask authorized
support to check whether the first draft was created. A reload loses unsaved
edits and cannot recover an ID that the browser never received.

If submission lost its response, keep the ID and ask support to check the
workflow and audit history before retrying. A later submit can return HTTP 409
(`COMMUNICATION_STYLE_VERSION_CONFLICT`) when the version is no longer a draft.
The conflict does not identify its current state. Only submit that same ID again
after confirming it remains a draft. Do not create a replacement to resolve a
conflict. A UI rollback cannot reverse a committed transition. Record the ID
before changing clients and use the governed approval process for any decision.
