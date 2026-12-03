/**
 * 일괄 작업(일괄 등록·Deploy·여러 건 삭제/켜기·그룹 삭제)의 응답을 보여 준다.
 * 서버는 하나라도 실패하면 아무것도 바꾸지 않고 400 {error, problems} 를 돌려준다(BatchRefusedAdvice).
 * docs/BULK_ATOMICITY_PLAN.md §3.2
 *
 *   CtsBulk.failureText(xhr)  alert 에 띄울 글. problems 는 30개까지 적고 나머지는 개수만 적는다
 *   CtsBulk.post(url, body)   JSON 으로 보내고, 실패하면 failureText 를 alert 로 띄운다. jqXHR 을 돌려준다
 */
(function (global) {
    const SHOWN = 30;

    function failureText(xhr) {
        const body = xhr && xhr.responseJSON;
        if (body && Array.isArray(body.problems)) {
            const list = body.problems.slice(0, SHOWN).join('\n');
            const more = body.problems.length > SHOWN ? '\n… and ' + (body.problems.length - SHOWN) + ' more' : '';
            return body.error + '\n\n' + list + more;
        }
        if (body && body.error) return body.error;
        return 'Failed: ' + (xhr ? xhr.status + ' ' + xhr.responseText : 'no response');
    }

    function post(url, body) {
        return $.ajax({ url: url, type: 'POST', contentType: 'application/json', data: JSON.stringify(body) })
            .fail(function (xhr) { alert(failureText(xhr)); });
    }

    global.CtsBulk = { failureText, post };
})(window);
