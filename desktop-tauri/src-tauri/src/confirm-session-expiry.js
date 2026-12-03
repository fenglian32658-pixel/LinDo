(async function confirmSessionExpiry(inspectForumDocument) {
    if (location.origin !== 'https://linux.do') return false;
    const get = (path, accept) => fetch(path, {
        credentials: 'same-origin', cache: 'no-store', redirect: 'error',
        headers: {Accept: accept}, signal: AbortSignal.timeout(8000)
    });
    try {
        const me = await get('/session/current.json', 'application/json');
        if (me.redirected || me.headers.get('cf-mitigated') ||
            !(me.headers.get('content-type') || '').includes('application/json')) return false;
        const body = await me.json();
        if (!body || typeof body !== 'object' || Array.isArray(body)) return false;
        const rejected = me.status === 401 || me.status === 404;
        const guest = me.status === 200 && body.current_user === null;
        if (!rejected && !guest) return false;
        const home = await get('/', 'text/html');
        if (home.status !== 200 || home.redirected || home.headers.get('cf-mitigated') ||
            !(home.headers.get('content-type') || '').includes('text/html')) return false;
        const doc = new DOMParser().parseFromString(await home.text(), 'text/html');
        return inspectForumDocument(doc).guest === true;
    } catch (_) {
        return false;
    }
})
