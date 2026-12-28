# Recovering a saved style draft after sign-in

If a maker's session expires between save and submit, sign in again from the style
editor. The editor retains only the saved draft ID in persona-scoped browser session
storage. If storage is unavailable or the tab changed, enter the previously recorded
ID in **Existing saved draft ID**. Submit sends that saved version; it does not save
the current form or publish anything. Recovered draft content is not loaded in this
view and must not be inferred from the current published style.

Treat `IN_REVIEW` as confirmed only after a successful service response and verify
the version and ID. A separate authorized bank approver must verify the draft's
persona and saved content before using the governed publication flow. Technical
review by an agent does not constitute that approval. Never repair workflow state
with a direct database update or impersonate another approver.
