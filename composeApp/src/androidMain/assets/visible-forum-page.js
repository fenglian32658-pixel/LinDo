(function inspectForumDocument(doc, verificationPage = false) {
    if (location.origin !== 'https://linux.do') return {};
    if (doc.querySelector('#challenge-running, #challenge-stage, #challenge-form') ||
        /^(Just a moment|请稍候|Attention Required!?|Security Check)(?:\.{3}|…|\s*\|\s*Cloudflare)?$/i.test((doc.title || '').trim()))
        return {challenge:true};
    if (doc === document && doc.readyState === 'loading') return {};
    const el = doc.getElementById('data-preloaded');
    const forum = Boolean(el || doc.querySelector('[data-discourse-setup]'));
    if (verificationPage && !forum && doc.querySelector('.cf-turnstile, iframe[src^="https://challenges.cloudflare.com/"]'))
        return {challenge:true};
    const csrf = doc.querySelector('meta[name="csrf-token"]')?.content || '';
    let user = null, guest = false;
    if (el) {
        try {
            const data = JSON.parse((el.textContent || '').trim() || el.getAttribute('data-preloaded'));
            const value = typeof data.currentUser === 'string' ? JSON.parse(data.currentUser) : data.currentUser;
            if (value && Number(value.id) > 0 && typeof value.username === 'string' &&
                value.username.trim() && value.username !== 'linuxdo_user') user = value;
            guest = value == null && Object.keys(data).length > 0 && Boolean(
                data.site || data.siteSettings || doc.querySelector('html.anon, meta[name="discourse_current_homepage"]') || csrf);
        } catch (_) { /* An incomplete preload is inconclusive. */ }
    }
    return {forum, csrf, current_user:user, guest};
})
