# Printers and the Windows print helper
keywords: printer, print, KOT printer, bill printer, USB printer, thermal, 58mm, 80mm, network printer, LAN printer, Bluetooth printer, print helper, Windows, cash drawer, printer offline, not printing, reprint, प्रिंटर, प्रिंट नहीं हो रहा

## How printing works
Every KOT, bill and report becomes a print job in the cloud. A print station picks it up and prints it: an Android counter prints to network (LAN/Wi-Fi) and Bluetooth printers; the Windows print helper prints to USB and any printer installed in Windows. Each job prints once; the sender sees "waiting", "printed" or "failed".

## Add a printer
Website → Menu & floor → Kitchens & printers: add the printer, choose its connection, paper width (58 or 80 mm) and which device prints for it, mark the bill printer, and link each kitchen to its KOT printer. Copies and auto-print are in Billing settings.

## Windows print helper (USB printers)
In the website open Devices → Add → Print helper and note the code. Run the Tellex print helper on the Windows computer the printer is plugged into and type the code. It runs in the background, starts when that Windows user signs in, and sends the computer's printer list to Tellex. Then in Kitchens & printers add the printer as "Installed on a Windows computer", choose the helper under "Printed by", and pick the printer from the list. To check a printer from that computer, run the helper with -test and the printer's name. If the helper is removed in Devices, it stops and must be registered again with a new code. It can also open the cash drawer connected to the printer. For safety the helper prints only to printers installed on its own computer: a job for any other printer name is refused and shows as failed. It talks to Tellex only over a secure (https) connection.

## "Kitchen printer offline"
If no print station picks up a KOT within about 20 seconds, the waiter and counter see "Kitchen printer offline". Check that the counter or computer is on and online and the printer has paper and power. The KOT still shows on the kitchen screen, and the job prints when the station is back. A job picked up again after a failure prints marked as a reprint.
