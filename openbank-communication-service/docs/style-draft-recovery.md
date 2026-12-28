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
