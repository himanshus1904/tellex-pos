# Tellex print helper (Windows)

A small Windows program that prints Tellex KOTs, bills and slips on the printers installed on its computer: USB thermal printers above all, and any printer Windows can print to. It can also open the cash drawer wired to the printer.

## How it works
- The cloud renders every job to ESC/POS bytes at the printer's paper width. The helper claims its jobs (`POST /v1/print/claim`), hands the bytes to the Windows spooler unchanged (RAW, or XPS_PASS for XPS-only drivers), and reports printed or failed (`POST /v1/print/{id}/done`).
- A job that is not reported within 45 seconds is handed out again, marked as a reprint. A crash or a power cut never loses a KOT.
- It reports the computer's printers (`POST /v1/print/printers`), so the website can offer them by name in Kitchens & printers.
- If the website gives a new server address, the helper saves it and uses it from then on.
- If the device is removed in the website, the helper stops, forgets its sign-in and says so.
- It prints only to printers installed on this computer; a job naming any other printer (for example a network share) is refused and shows as failed in the website.
- It talks to the server only over https (http is accepted only for `localhost` during development), and ignores a "server moved" notice to an address that is not https.

## Use
1. In the website, open Devices → Add → Print helper. Note the 8-character code.
2. Run `tellex-print-helper.exe` on the computer the printer is plugged into, and type the code.
3. It runs in the background and starts when this Windows user signs in.
4. In the website, open Kitchens & printers, add a printer with "Installed on a Windows computer", choose this helper, then pick the printer.

Other commands, from a command prompt:

```
tellex-print-helper -printers          list this computer's printers
tellex-print-helper -test "Printer"    print a test slip
tellex-print-helper -status            what it is connected to; where the settings and log are
tellex-print-helper -startup off       stop starting with Windows
```

Settings and the log are in `%APPDATA%\Tellex`. The device token is sealed for the Windows user (DPAPI), so a copied settings file does not work elsewhere.

## Build
```
go test ./...
GOOS=windows GOARCH=amd64 go build -ldflags "-H windowsgui -X main.Version=1.0.0 -X main.DefaultServer=https://<api address>" -o bin/tellex-print-helper.exe .
```
The release build must be code-signed (Authenticode) before it is shared, or Windows SmartScreen warns on every install.

Off Windows the program builds with stand-ins: "printing" writes files to the settings folder. This is for development only.
