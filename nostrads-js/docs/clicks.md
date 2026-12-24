# Click confirmation

With website confirmation enabled, a click opens your landing page directly. The delegate waits for your server to confirm the visit before paying. If the confirmation never arrives, the offer expires unpaid.

In the [advertiser console](../console/), enable **Require website confirmation** on the creatives you want to check. **Campaign HTML** updates as you enter their landing pages. Use **Copy HTML** and paste the same script once before `</body>` on each landing page. Replace the script when you add, remove or replace a creative.

After publishing, open **Required server setup** and select each creative to install its endpoint and set its secret on your server. Only the matching creative sends a confirmation, even when several share a landing page.

If you only need to count visits, use [click tracking](protocol.html#tracking-clicks) without enabling confirmation.
