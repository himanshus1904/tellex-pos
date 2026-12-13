# DineX 3.0: features

DineX is a restaurant billing and management system for Indian restaurants. All data is kept in one cloud. Owners and managers work in a website. Counters, waiters and kitchens use registered devices that work over Wi-Fi or mobile data.

## Where each person works

| Who | Where | Sign-in |
|---|---|---|
| Owner, manager, accountant | Website (any browser), plus the dashboard in the Android app | Mobile number and one-time code |
| Cashier | Android counter app or web POS on a registered computer | Staff PIN |
| Waiter | Android app on their phone | Staff PIN |
| Kitchen | Kitchen screen in any browser (TV, tablet or PC) | Registered device; no PIN |
| Customer-facing display | Any browser | Registered device |

## Restaurants with several outlets
- A business can have many outlets. All outlets share one menu, and each outlet can change an item's price, tax or availability, or hide it.
- Each outlet has its own GSTIN, FSSAI number, address, bill series, tables, kitchens, printers and time zone.
- Staff can be limited to some outlets. A manager limited to some outlets manages only the staff of those outlets.
- Reports and the dashboard work for one outlet or for all of them together.

## Billing and orders
- Dine-in with tables and areas, takeaway, delivery and online orders. Each order type can have its own price.
- KOTs go to each kitchen's printer and kitchen screen. Kitchen timers use the server clock.
- Running tables can be moved and merged. Items can be cancelled with a reason, printed on a cancel slip.
- Payment by cash, card, UPI (with the outlet's QR code), split payment, credit (pay later) and wallet.
- Discounts have limits by role. A larger discount needs a manager's PIN approval, which can be used only once.
- Void, reprint and the bill link (`/b/...`), which shows paid or unpaid.
- Bill numbers are gapless for each outlet and financial year.
- Day open and close, with the X and Z reports.
- A double-tapped button or a retry on a weak network never makes a second KOT or payment.

## Billing when the internet is down
- An Android counter keeps billing: new orders, running tables it already has, and cash, card or UPI. It prints on its own printers.
- Offline bills use the counter's own series (for example C1/24-25/0001).
- When the internet returns, bills upload by themselves and are saved exactly once.
- Uploaded bills are checked against menu prices and approvals, and differences are noted for review.
- Credit, wallet and closing the day need the internet. The time a counter may bill offline is set in Billing settings (72 hours by default).

## Printing
- Thermal printers 58 mm and 80 mm, with English and Hindi on KOTs and bills.
- The Android counter prints to network (LAN or Wi-Fi) and Bluetooth printers.
- The Windows print helper prints to USB printers and any printer installed in Windows, and can open the cash drawer.
- Each job prints once. The sender sees whether it is waiting, printed or failed. "Kitchen printer offline" shows after about 20 seconds without a print station.
- The web POS can also print a bill from the browser.

## Website for owners and managers
- **Getting started:** a setup wizard for the business, outlets, GST and FSSAI, menu, tables, staff and devices.
- **Menu:** categories, items, sizes and add-ons, CSV import, mark items out of stock.
- **Floor and kitchen:** tables and areas, kitchens and printers.
- **People and devices:**
  - staff with roles, PINs and outlet access;
  - devices registered by QR code or 8-character code;
  - removing a device signs it out at once.
- **Settings:** taxes, billing rules, discount limits, idle lock, the UPI QR code.
- **Your colour:** the owner picks one colour in Settings, Colours. DineX works out the other shades and keeps text readable (it tells the owner if it had to darken the colour). The website, counters, waiter phones, kitchen screens and the bill link all follow it within a moment. Reset brings back DineX purple.
- **Customers:**
  - customers shared across outlets;
  - credit with a limit for each outlet, set only by an owner or manager;
  - dues receipts;
  - wallet top-up with bonus;
  - message consent and opt-out.
- **Money:** expenses, stock in and out, current stock.
- **Dashboard:** sales, bills, average bill, top items, payment modes and comparison with the previous period. Its totals match the X and Z report.
- **Reports (25):**
  - sales summary, items, categories, payment modes, order types, aggregator, paid bills;
  - waiter sales, hourly, voids, cancelled items and KOTs, deleted and NC KOTs, discounts;
  - tax (B2B and B2C), day book, trial balance, creditors, expenses, delivery collection, stock;
  - audit.

  All export to CSV and Excel.

## Zomato and Swiggy orders (add-on)
- Connect through the restaurant's own integrator account. The setup screen has a connection test.
- New orders ring on every counter. Accepting an order creates the POS order and prints its KOT. If two counters tap Accept together, only one order is made.
- Automatic accept, alerts for orders left waiting, and marking an order Ready, which settles it as paid online.
- Menu prices for each platform, item on/off and store pause are sent to the platforms.
- An event timeline, failed calls with retry and the raw order details are kept for disputes.

## SMS and WhatsApp messages
- Use the restaurant's own provider, with DLT template variables.
- Eight events can send a message:
  - bill after payment;
  - takeaway order ready;
  - out for delivery;
  - credit bill;
  - dues received;
  - wallet top-up;
  - feedback request;
  - day-end summary to the owner.
- Messages respect consent, opt-out (including a STOP reply) and polite hours. If one channel fails, another is tried. Delivery receipts are recorded.
- Voiding a bill cancels its pending messages.

## Payout check (add-on)
- Rate cards and settlement cycles for each platform, with recorded payouts posted to the books.
- Upload a platform's payout file to compare it with your own bills and rate card, order by order.

## AI Assistant (add-on)
- Ask about sales, items, bills, KOTs, customers' dues, staff sales, stock and payouts in English or Hindi, on the website or the Android app.
- It answers from the restaurant's own data, only for the outlets the person can see. Staff without report access get help answers only.
- It has a monthly allowance for each outlet.

## Security and reliability
- **Separation and permissions:**
  - Each business's data is kept apart inside the database itself.
  - Every action checks the person's role and outlet, and is written to the audit log with the staff member and device.
- **Sign-in:**
  - Sign-in codes are limited for each number and overall.
  - Staff PINs lock after wrong tries.
  - Removing a staff member or a device ends their sessions at once.
- **Restaurant-entered keys:**
  - Integrator and message provider keys are stored encrypted.
  - DineX calls those addresses only over https on the public internet.
- **Backups:** daily encrypted backups are copied to a separate location.
- **Tested load:** tested with 50 restaurants billing at the same time at several times a busy dinner rush, with no errors and every bill, payment and ledger entry checked afterwards.
