const slowAfterMs = 3000;

// Observe one signed creative. Its first OK makes it public even if the editor
// is still waiting for the other relays before moving to the next creative.
export function trackRelays(panel, creative, hasMore, allowPartial) {
    const label = panel.querySelector('#publication-label');
    const bar = panel.querySelector('progress');
    const note = panel.querySelector('#relay-warning');
    const button = panel.querySelector('#continue-publication');
    let timer, resolve;
    let closed = false;
    let slow = false;
    let accepted = 0, failed = 0, total = 0;
    const finished = new Promise(done => { resolve = done; });

    function close(proceed = false) {
        if (closed) return;
        closed = true;
        clearTimeout(timer);
        button.onclick = null;
        note.hidden = button.hidden = true;
        panel.classList.remove('relay-warning');
        bar.removeAttribute('value');
        resolve(proceed);
    }

    function render() {
        const pending = total - accepted - failed;
        const relays = total === 1 ? 'relay' : 'relays';
        label.textContent = `Creative ${creative} · ${accepted} of ${total} ${relays} confirmed`;
        bar.max = total;
        bar.value = accepted;
        if (accepted && (accepted === total || allowPartial)) {
            close();
            return;
        }
        if (!total || (!slow && pending)) return;

        panel.classList.add('relay-warning');
        const details = [];
        if (pending) details.push(pending === 1 ? '1 relay is slow.' : `${pending} relays are slow.`);
        if (failed) details.push(failed === 1 ? '1 relay did not confirm.' : `${failed} relays did not confirm.`);
        if (!accepted) details.push('Waiting for at least one confirmation.');
        else {
            details.push('This creative is live.');
            if (hasMore) details.push('If you continue, one relay per creative is enough for the rest of this campaign.');
        }
        note.textContent = details.join(' ');
        note.hidden = false;
        button.hidden = !accepted;
    }

    button.onclick = () => {
        if (accepted) close(true);
    };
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
        wait: () => timer ? finished : false,
        close
    };
}
