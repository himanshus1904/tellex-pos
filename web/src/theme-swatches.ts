// The ready-made colours offered on the Colours screen. These are choices a person can pick (data sent to the server,
// which derives every shade and keeps text readable), not styling, so this file is the one place outside the token file
// that may write colours; the colour guard test allows it by name.

export const DEFAULT_PICK = '#8B55FF'

export const SWATCHES: { hex: string; name: string }[] = [
  { hex: DEFAULT_PICK, name: 'DineX purple' },
  { hex: '#2563EB', name: 'Blue' },
  { hex: '#0891B2', name: 'Teal' },
  { hex: '#16A34A', name: 'Green' },
  { hex: '#65A30D', name: 'Olive' },
  { hex: '#EAB308', name: 'Yellow' },
  { hex: '#EA580C', name: 'Orange' },
  { hex: '#DC2626', name: 'Red' },
  { hex: '#DB2777', name: 'Pink' },
  { hex: '#7C2D12', name: 'Brown' },
  { hex: '#4F46E5', name: 'Indigo' },
  { hex: '#374151', name: 'Charcoal' },
]

/** "8b55ff", "#8B55FF" -> "#8B55FF"; anything else -> null (shorthand and names are not accepted, as on the server). */
export function normaliseHex(text: string): string | null {
  const t = text.trim().replace(/^#/, '')
  return /^[0-9a-fA-F]{6}$/.test(t) ? '#' + t.toUpperCase() : null
}
