# Website confirmation

A visitor opens your landing page directly. You choose when an interaction qualifies for payment. The default window is seven days from the viewer’s payment request. You can set 1 to 30 days, up to the creative’s expiry.

## Install the campaign snippet

1. In the [advertiser console](../console/), select a delegate that offers website confirmation. Enable **Require website confirmation** on each relevant creative.
2. Enter your normal HTTPS URL. The viewer adds the [tracking fields](protocol.html#tracking-interactions) after the URL’s `#` when someone activates the ad.
3. Choose the confirmation method. **Browser** confirms arrival immediately and exposes the secret in the page. **Server** lets you verify an action privately, such as a completed order. Install the matching handler under **Server integration** and keep its secret on your backend.
4. Save and publish. Copy **Campaign HTML** before `</body>` on each landing page. One script covers the campaign.

You can install several campaigns on the same page. Each script checks the advertiser public key and creative ID before sending a confirmation. Install each creative only once. Replace the old snippet when you update the campaign.

## Update a campaign

Editing the same creative preserves its identifier, secret and current spending window on the same delegate. The script keeps working for new offers. Replacing a revision closes its outstanding unconfirmed offers. Update the integration when adding or removing creatives, changing delegates or confirmation URLs, or rotating a secret. Switching methods generates a new secret. Publish the change before using it.
