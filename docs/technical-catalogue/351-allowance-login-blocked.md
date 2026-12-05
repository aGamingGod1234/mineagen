# #351 Treat a used-up allowance or expired login as blocked, not a 2-second retry

- **Problem:** When the AI's model account ran out of allowance or its login expired, the coordinator saw only "turn failed" and retried the same account every 2 seconds, so the bot froze with no visible reason.
- **Solution:** Keep the provider's typed error, name "allowance used up" and "login expired", and treat both as blocked: wait for the reset, and show the reason in the operator's Usage view.
- **Result:** Retries during a quota wall drop from up to about 1,800 an hour to at most 60 (rate limit), 30 (login) or 6 (known reset) an hour. Estimated from the lease timings and confirmed in a coordinator test (retry within 3.5 s before, none after); not measured on a live account.
