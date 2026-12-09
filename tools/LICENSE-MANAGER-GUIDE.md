# Tellex POS: issuing activation keys

You need three things. Keep the second and third apart.

| What | Where | Keep it |
|---|---|---|
| `license-manager.html` | this folder | Can be shared inside Tellex. It contains no secrets. |
| Signing key file: `tellex-license-signing-key-1.tlxkey` | `TellexPOS/keys/` | **Secret.** Keep a copy on a pen drive or in a password manager. |
| Passphrase | `TellexPOS/keys/license-signing-passphrase.txt` | **Secret.** Store it separately from the key file, then delete the text file. |

If both the key file and the passphrase are lost, no new keys can be made. A new key number can then be created, but it only works after an app update. Anyone who has both can create keys, so treat them like a bank password.

## How a restaurant gets activated

1. In Tellex POS the restaurant taps **Upgrade** (or More → **License & plan**) and then **WhatsApp Account Manager**. Their message includes the restaurant name and the **device code**, for example `RVQVT-FVZPV-HZ04`.
2. Open `license-manager.html` in Chrome or Edge. It works without internet.
3. Choose the key file, type the passphrase, then click **Unlock**.
4. Fill in the restaurant name, mobile and device code, then choose the plan.
   - If the device code has a typing mistake, the page tells you.
   - For a renewal, the start date moves to the day after the current plan ends. No days are lost.
5. Click **Issue activation key**, then **Open WhatsApp** (or **Copy WhatsApp message**) and send it.
6. The restaurant taps **Paste**, then **Activate**. They can paste the whole message.

## Good to know

- **One key, one device.** A key works only on the device whose code it was made for. Each key also has an end date. The same key can't be used twice, and an older key can't replace a newer one.
- **When a plan ends:**
  - 7 days before the end date, the app shows a reminder.
  - After the end date there are 3 grace days.
  - After that, new orders and bills pause. Reports, backup, old bills and End Day keep working.
  - A day that was already started can finish its service.
- **Phone reset:** if the restaurant factory-resets the device or clears the app's data, the device code changes and they need a new key. Clearing data also erases the restaurant's data unless they restore a backup.
- **Register:** the page saves every key you issue in this browser, under **Register**.
  - Click **Download register (CSV)** regularly.
  - **Needs attention** lists restaurants whose plan ends within 15 days or is in grace.
  - To move the register to another computer, use **Import CSV**.
- **Checking a key:** **Verify key** shows whether a key is genuine and which device and dates it is for.
