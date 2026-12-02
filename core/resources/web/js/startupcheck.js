import { h, icon } from './util.js';
import { api } from './api.js';
import { S } from './bus.js';
import { modal, toast } from './dialogs.js';

/** The start-up check dialog. auto = started by the page itself at start-up (counts as the check being shown). */
export function showStartupCheck(auto = false) {
  const list = h('div.sc-list', { 'aria-live': 'polite' });
  const summary = h('p.sc-summary', 'Checking this computer…');
  const every = h('input', { type: 'checkbox', checked: S.state?.checkEvery === true, onchange: async e => {
    try { await api.saveStartupCheck(e.target.checked); toast(e.target.checked ? 'The check will run every time vKNX starts.' : 'The check will not run at start-up any more. You can run it from Settings.'); }
    catch (err) { e.target.checked = !e.target.checked; toast('Could not change the setting: ' + err.message); }
  } });
  let result = null, again, copy;
  const run = async (first) => {
    again.disabled = true; copy.disabled = true;
    list.replaceChildren(); summary.textContent = 'Checking this computer…';
    try {
      result = await api.check(first);
      for (const i of result.items)
        list.append(h(`div.sc-item.${i.status}`, icon(i.status === 'ok' ? 'check' : i.status === 'warn' ? 'alert' : 'close'),
          h('div', h('b', i.title), h('div.hint', i.detail))));
      const bad = result.items.filter(i => i.status !== 'ok').length;
      summary.textContent = bad ? `${bad === 1 ? 'One thing needs' : bad + ' things need'} attention before ETS can work with vKNX.` : 'All good. ETS should find vKNX.';
      copy.disabled = false;
    } catch (e) { summary.textContent = 'The check could not run: ' + e.message; }
    again.disabled = false;
  };
  modal({
    title: 'Start-up check',
    body: h('div', summary, list,
      h('label.sc-every', every, 'Run this check every time vKNX starts')),
    buttons: close => [
      copy = h('button.btn', { disabled: true, onclick: async () => {
        const text = 'vKNX start-up check\n' + result.items.map(i => `[${i.status.toUpperCase()}] ${i.title}: ${i.detail}`).join('\n');
        try { await navigator.clipboard.writeText(text); toast('Copied. You can paste it into a message.'); } catch (e) { toast('Could not copy.'); }
      } }, 'Copy result'),
      again = h('button.btn', { onclick: () => run(false) }, 'Run again'),
      h('button.btn.primary', { onclick: close }, 'Close')],
  });
  run(auto);
}
