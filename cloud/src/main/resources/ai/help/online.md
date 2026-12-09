# Zomato and Swiggy orders
keywords: zomato, swiggy, online order, aggregator, integration, middleware, accept, reject, prep time, store open close, pause store, item off, menu sync, send menu, ring, alarm, missed order, webhook, token, cancelled, do not cook, ऑनलाइन ऑर्डर

## Setup (owner)
Website → Integrations → Zomato & Swiggy → Connection. Online orders come through an integrator account the restaurant holds. Enter its address, username, API key and this outlet's store ID, the usual preparation minutes, the owner alert time, and whether to accept orders by themselves if nobody answers. Save, then paste the webhook address and token shown into the integrator account (the token is shown only once; Make new token replaces it). Press Test connection. Only the owner can change the connection; a manager can test it and send the menu. Online orders is an add-on; ask Tellex support if it is not on.

## Receiving orders
A new order rings on every counter (the app, even on the PIN screen, and the browser counter) and on the website until someone answers. Accept with a preparation time: this makes the POS order and prints the KOT. Reject with a reason (a cashier may need a manager's PIN). Only the first person's answer counts; others see who answered. Orders can be accepted only while the day is open. If nobody answers in time, the owner gets an alert; with auto-accept on, Tellex accepts it. Mark Food ready when it is packed: the bill is made as paid online. When the rider picks it up, the bill is made by itself if nobody pressed Food ready.

## Cancelled orders
If the platform cancels an order that is being cooked, a "do not cook" slip prints in the kitchen. If it was already billed, the order is flagged for checking, because the platform may still pay for it.

## Menu, store and items
After changing the menu, open Menu & items and press Send menu now; Zomato and Swiggy each get their own prices. Switch an item off when it runs out (this also marks it out at the counter), or pause Zomato or Swiggy for a while, from the website or the counter.

## Checking an order
Past orders lists every order with its bill. Details shows the timeline (received, shown on a counter, accepted, ready, billed), the calls made to the integrator, and exactly what the platform sent, for disputes. Calls to integrator lists failed calls with a Retry button; fix the problem first (often the API key).
