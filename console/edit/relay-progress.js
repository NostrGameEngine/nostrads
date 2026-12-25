const slowAfterMs = 3000;

// Observe one signed creative. Its first OK makes it public even if the editor
// is still waiting for the other relays before moving to the next creative.
export function trackRelays(panel, allowPartial, onProgress) {
    const note = panel.querySelector('#relay-warning');
    const actions = panel.querySelector('#publication-decision');
    const yes = panel.querySelector('#continue-publication');
    const no = panel.querySelector('#stop-publication');
    let timer, resolve;
    let closed = false;
    let slow = false;
    let accepted = 0, failed = 0, total = 0;
    const finished = new Promise(done => { resolve = done; });

    function close(decision) {
        if (closed) return;
        closed = true;
        clearTimeout(timer);
        yes.onclick = no.onclick = null;
        note.hidden = actions.hidden = true;
        panel.classList.remove('relay-warning');
        resolve(decision);
    }

    function render() {
        if (!total) return;
        const pending = total - accepted - failed;
        const relays = total === 1 ? 'relay' : 'relays';
        const label = accepted ? `${accepted} of ${total} ${relays} confirmed` : `Publishing to ${total} ${relays}…`;
        onProgress(label, accepted / total);
        if (accepted && (accepted === total || allowPartial)) {
            close();
            return;
        }
        if (!slow && pending) return;

        panel.classList.add('relay-warning');
        note.hidden = false;
        if (!accepted) {
            note.textContent = 'Waiting for a relay to confirm publication…';
            return;
        }
        note.textContent = pending
            ? 'Published, but some relays haven’t responded. Continue anyway?'
            : 'Published, but some relays didn’t confirm. Continue anyway?';
        if (actions.hidden) {
            actions.hidden = false;
            no.focus();
        }
    }

    yes.onclick = () => { if (accepted) close('continue'); };
    no.onclick = () => { if (accepted) close('stop'); };
    return {
        report(confirmed, unsuccessful, targets) {
            if (closed) return;
            if (!timer) {
                timer = setTimeout(() => {
                    slow = true;
                    if (!closed) render();
                }, slowAfterMs);
            }
            accepted = confirmed;
            failed = unsuccessful;
            total = targets;
            render();
        },
        wait: () => timer ? finished : undefined,
        close
    };
}
