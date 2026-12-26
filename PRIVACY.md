# Privacy Policy

*Last updated: December 26, 2026*

Eddy is an open-source Android app ([source code](https://github.com/eddy-mobile/eddy)) that lets an AI assistant of
your choice build and install apps on your phone. This policy explains what data Eddy and Eddy's hosted relay
handle. Contact: **pier.wdz@gmail.com** (the maintainer of the Eddy project).

## In short

- No account, no ads, no analytics, no tracking.
- Your apps, their sources and your signing key stay on your phone.
- The hosted relay forwards messages between your assistant and your phone and does not store their content.

## The Eddy app

- **On your phone:** the sources of your apps, Eddy's settings and a local log. Your signing key is generated in the
  phone's secure hardware and cannot be exported. Eddy does not send any of this anywhere except as described below.
- **Push wake-ups (Firebase Cloud Messaging, Google):** to wake your phone when an assistant needs it, Eddy registers
  with Google's Firebase Cloud Messaging and gives the push token to the relay. The push message itself is empty.
  Google processes the token and device data needed to deliver it under
  [Google's privacy policy](https://policies.google.com/privacy). You can use UnifiedPush instead
  (Developer Tools → Push), or your own relay, which keeps the phone connected without push.
- **Native builds (optional, GitHub):** if you set them up, Eddy signs in to *your* GitHub account and pushes your
  app's sources to *your* repository, where GitHub Actions builds them. The GitHub token stays on your phone.
  GitHub's [privacy statement](https://docs.github.com/site-policy/privacy-policies/github-general-privacy-statement) applies.
- **Installing APKs from a URL:** Eddy downloads the APK from the address the assistant gives.

## The hosted relay (eddy-relay.eddy-app.workers.dev)

The relay runs on Cloudflare Workers. It:

- **forwards** MCP messages between your assistant and your phone. They can contain your apps' code, files the
  assistant reads, and basic device information (for example the Android version). Messages are encrypted in transit
  (HTTPS) but are readable by the relay while being forwarded; **they are not stored or logged**;
- **stores, per phone:** the push token (or your UnifiedPush endpoint), whether access was revoked, and a copy of
  Eddy's tool list so that assistants can discover it without waking your phone. This contains no personal content;
- **does not store** assistant registrations, sign-in tokens or access tokens: they are encrypted and carried by the
  assistant itself. Pairing codes live in memory for at most 10 minutes;
- **processes IP addresses** to limit request rates. Cloudflare, as the hosting provider, processes connection data
  under [Cloudflare's privacy policy](https://www.cloudflare.com/privacypolicy/).

When you tap *Revoke access* in Eddy, the relay deletes that phone's push token; what remains (a "revoked" marker
and the tool list) says nothing about you. You can avoid the hosted relay entirely by running your own
(`relay/relay.py`).

## Your AI assistant

Claude, ChatGPT, Gemini or any other assistant you connect receives what you ask and what Eddy returns to it, under
its own provider's privacy policy. Eddy does not control what the provider does with your conversations.

## Your rights

You can ask what data concerning you is processed by the hosted relay, and ask for its deletion, by writing to
**pier.wdz@gmail.com**. Since the relay stores no names or accounts, we may need your phone's help to identify its data
(for example by revoking access from Eddy).

## Children

Eddy is not directed at children under 13.

## Changes

Changes to this policy are published in this file; its history is visible in the repository.
