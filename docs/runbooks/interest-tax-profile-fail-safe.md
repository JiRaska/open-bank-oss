# InterestTaxProfileFailSafe

interest-service could not read an account or party while resolving a withholding-tax profile and
used the default (CZ-resident individual). The default can differ from the right treatment for a
non-resident or a legal entity.

1. Find the warning `tax profile for account ... unresolved` in the interest-service log; it names
   the account and the failure.
2. Fix the failing read (account-service or party-service availability, policy, or the record).
3. Check the tax withheld for that account and period, and correct it before it is reported.

The alert stays up for 5 days after the last failure. It does not clear when the cause is fixed.
