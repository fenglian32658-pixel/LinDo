(async function confirmSessionExpiry(inspectForumDocument, visiblePage = false) {
    if (location.origin !== 'https://linux.do') return false;
    const get = (path, accept) => fetch(path, {
        credentials: 'same-origin', cache: 'no-store', redirect: 'error',
        headers: {Accept: accept}, signal: AbortSignal.timeout(8000)
    });
    try {
        const me = await get('/session/current.json', 'application/json');
        if (me.redirected || me.headers.get('cf-mitigated')) return false;
        const rawText = (await me.text()).trim();
        const ct = (me.headers.get('content-type') || '').toLowerCase();
        let rejected = false;
        let guest = false;
        if (me.status === 404 && rawText === '' && (!ct || ct.startsWith('text/plain') || ct.includes('application/json'))) {
            // Discourse SessionController.current returns an empty HTTP 404 body for guests.
            rejected = true;
        } else if (ct.includes('application/json') && rawText.startsWith('{')) {
            const body = JSON.parse(rawText);
            if (!body || typeof body !== 'object' || Array.isArray(body)) return false;
            const errType = typeof body.error_type === 'string' ? body.error_type.toLowerCase() : '';
            rejected = me.status === 401 || me.status === 404 ||
                (me.status === 403 && (errType === 'invalid_access' || errType === 'not_logged_in'));
            guest = me.status === 200 && body.current_user === null;
        }
        if (!rejected && !guest) return false;
        // The user's site window is already an independent forum document. Read the
        // current page again after the request so a login/navigation wins the race.
        if (visiblePage) return inspectForumDocument(document, false, false, true).guest === true;
        const home = await get('/', 'text/html');
        if (home.status !== 200 || home.redirected || home.headers.get('cf-mitigated') ||
            !(home.headers.get('content-type') || '').includes('text/html')) return false;
        const doc = new DOMParser().parseFromString(await home.text(), 'text/html');
        return inspectForumDocument(doc).guest === true;
    } catch (_) {
        return false;
    }
})
