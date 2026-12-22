import {isAppKey} from './website-options.js?v=3';

const token = /^[A-Za-z0-9][A-Za-z0-9._:/-]{0,159}$/;

export function placementModeration(key) {
    const enabled = document.querySelector('#moderation-enabled');
    const options = document.querySelector('#moderation-options');
    const state = document.querySelector('#moderation-state');
    const list = document.querySelector('#moderator-rules');
    const add = document.querySelector('#add-label');
    const template = document.querySelector('#label-row');

    function refresh() {
        options.hidden = !enabled.checked;
        state.textContent = enabled.checked ? 'On' : 'Off';
        state.classList.toggle('enabled', enabled.checked);
        add.disabled = list.childElementCount >= 128;
        for (const button of list.querySelectorAll('button')) button.disabled = list.childElementCount === 1;
    }

    function addRow() {
        const row = template.content.firstElementChild.cloneNode(true);
        row.querySelector('button').addEventListener('click', () => {
            row.remove();
            refresh();
            list.dispatchEvent(new Event('input', {bubbles: true}));
        });
        list.append(row);
        refresh();
        return row;
    }

    addRow();
    enabled.addEventListener('change', refresh);
    add.addEventListener('click', () => {
        addRow().querySelector('input').focus();
        list.dispatchEvent(new Event('input', {bubbles: true}));
    });
    options.addEventListener('input', event => event.target.removeAttribute('aria-invalid'));

    function invalid(input, message) {
        key.closest('details').open = true;
        input.setAttribute('aria-invalid', 'true');
        input.focus();
        throw new Error(message);
    }

    return () => {
        if (!enabled.checked) return {};
        const moderatorKey = key.value.trim().toLowerCase();
        if (!isAppKey(moderatorKey)) invalid(key, 'Enter a valid public key for the moderator.');
        const rules = new Set();
        for (const row of list.children) {
            const [namespace, value] = row.querySelectorAll('input');
            for (const field of [namespace, value]) {
                if (!token.test(field.value.trim())) {
                    invalid(field, 'Start with a letter or number. You can also use dots, dashes, underscores, colons and slashes.');
                }
            }
            rules.add(namespace.value.trim() + '=' + value.value.trim());
        }
        return {moderatorKey, moderatorRules: [...rules]};
    };
}
