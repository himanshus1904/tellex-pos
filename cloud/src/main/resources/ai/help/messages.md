# SMS and WhatsApp messages to customers
keywords: SMS, WhatsApp, RCS, message, bill message, e-bill, bill link, feedback, order ready, out for delivery, dues, wallet, day end summary, template, DLT, sender id, entity id, provider, balance, opt out, STOP, consent, delivery report, मैसेज, एसएमएस, व्हाट्सऐप

## Who can set it up
Owners and managers, on the website: Integrations → SMS & WhatsApp. Messages go from the restaurant's own SMS, WhatsApp or RCS provider account. Tellex sends them; the provider charges the restaurant.

## Connect your provider
Connections tab → Set up on SMS, WhatsApp or RCS. Start from a preset (SMS link, SMS JSON, SMS form, or WhatsApp template in the Cloud API format) and paste the address from your provider's API page. Use {key} for the API key, {to} for the number, {msg} for the text, {sender}, {entity} and {template} for DLT values, and {var1}… for WhatsApp template values. The API key is kept encrypted and never shown again; leave it empty to keep the saved one. Then press Check connection: with a balance address it only reads the balance, otherwise it sends one real message to your number.

## Which messages go out
Messages tab → Edit on each one: bill paid (with the bill link), credit bill, order ready, out for delivery, dues received, wallet top-up, feedback request, and the day-end summary (to the owner's number). Pick the channels in the order to try them; if WhatsApp fails or the customer has not agreed to it, the next channel is used. Feedback can be sent after a delay; delayed messages never arrive between 9 PM and 9 AM.

## DLT rules for SMS
Write each SMS exactly as registered on DLT, with {customer}, {amount} and so on where DLT has {#var#}, and fill the DLT template ID. Each value is cut to 30 characters. For the bill link in SMS, keep the address as fixed text in the DLT template and put {link_id} at its end.

## Consent and STOP
Customers who said no to messages (tick "Customer asked for no messages" in Customers, or a STOP reply) get nothing from any outlet of the business. START or ticking "agreed" lets them back in. A connection can be set to message only customers who agreed; WhatsApp and RCS rules need this. Zomato and Swiggy customers are never messaged.

## Sent messages and delivery
The Sent messages tab lists every message with its status: waiting, sent, failed, too late or not sent, plus delivered or read when the provider sends delivery reports. Failed ones can be sent again. To get delivery reports and STOP replies, open Replies & delivery, press Make addresses and give both addresses to your provider. They are shown once; making new ones stops the old ones.

## When a provider stops working
After three refusals in a row the connection is marked Not working and the owner gets an alert. Messages then go by the next channel, and Tellex tries the connection again now and then. Fix it in Connections and press Check connection. Messages that wait too long are marked too late and are not sent.

## Bills that are cancelled
If a bill is voided before its message goes, the message is dropped.
