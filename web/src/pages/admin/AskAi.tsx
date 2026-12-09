// Ask AI: the assistant for owners, managers and accountants. Reads this outlet or all outlets that have the add-on;
// the question uses the allowance of the outlet picked at the top of the website first.

import { useState } from 'preact/hooks'
import { AiChat } from '../../ui/aichat'
import { PageHead, Select } from '../../ui/kit'
import { useOutlet } from '../Console'

export function AskAiPage() {
  const ctx = useOutlet()
  const withAi = ctx.business.outlets.filter((o) => o.addons.includes('AI'))
  const [scope, setScope] = useState<'outlet' | 'all'>('outlet')
  const here = ctx.outlet.addons.includes('AI')
  if (withAi.length === 0) {
    return (
      <>
        <PageHead title="Ask AI" sub="Ask about your sales, bills, items and cash in English, Hindi or Hinglish." />
        <div class="card"><p>Ask AI is an add-on. To switch it on for your outlets, contact your Account Manager.</p></div>
      </>
    )
  }
  const reading = scope === 'all' || !here ? 'all' : ctx.outletId
  return (
    <>
      <PageHead title="Ask AI" sub="Answers come from your live bills and settings. It can only read, never change anything.">
        {withAi.length > 1 && here && <Select label="Outlets" value={scope} onValue={(v) => setScope(v as 'outlet' | 'all')} options={[['outlet', ctx.outlet.name], ['all', 'All outlets']]} />}
      </PageHead>
      {!here && <div class="warn" style={{ marginBottom: 12 }}>{ctx.outlet.name} does not have Ask AI; answers cover {withAi.map((o) => o.name).join(', ')}.</div>}
      <AiChat key={reading} chatPath={`/v1/businesses/${ctx.business.id}/ai/chat`} feedbackPath={`/v1/businesses/${ctx.business.id}/ai/feedback`}
        extra={() => ({ outlet: reading, focus: ctx.outletId, context: { page: 'Ask AI', outlet: ctx.outlet.name } })} />
    </>
  )
}
