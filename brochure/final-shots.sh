#!/bin/zsh
# The whole photo shoot, in the order that keeps the demo data tidy: plain pages, website extras, then the counter flow (it creates bills and running tables).
cd "$(dirname "$0")"
node rebuild.mjs || exit 1
node shoot.mjs overview bills day dashboard reports menu floor kitchens staff devices customers expenses stock payouts online messages start profile colours settings
node shoot.mjs bills-drawer customer-drawer menu-sizes online-order team-masked ai payouts-file colours-green
node shoot.mjs pos devices
echo "SHOOT DONE"
