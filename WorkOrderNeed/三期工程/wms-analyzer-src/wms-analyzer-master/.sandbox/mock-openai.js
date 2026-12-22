/*
 * 模拟 OpenAI 兼容服务，用于端到端验证 Agent 链路。
 * 第一轮返回 reasoning + 一个 search_code 工具调用；拿到工具结果后返回最终结论。
 * 用法: node mock-openai.js [port]
 */
const http = require('http');

const PORT = parseInt(process.argv[2] || '9099', 10);
let requestSeq = 0;

function sse(res, obj) {
    res.write('data: ' + JSON.stringify(obj) + '\n\n');
}

const server = http.createServer((req, res) => {
    if (req.url.indexOf('/v1/chat/completions') < 0) {
        res.writeHead(404, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: { message: 'not found: ' + req.url } }));
        return;
    }
    let body = '';
    req.on('data', function (c) { body += c; });
    req.on('end', function () {
        let payload = {};
        try { payload = JSON.parse(body); } catch (e) { /* ignore */ }
        requestSeq++;
        const msgs = payload.messages || [];
        const toolResults = msgs.filter(function (m) { return m.role === 'tool'; });
        const hasTools = Array.isArray(payload.tools) && payload.tools.length > 0;

        console.log('[mock] #' + requestSeq + ' stream=' + payload.stream
            + ' tools=' + (hasTools ? payload.tools.length : 0)
            + ' toolResults=' + toolResults.length
            + ' reasoning_effort=' + JSON.stringify(payload.reasoning_effort));

        res.writeHead(200, {
            'Content-Type': 'text/event-stream; charset=utf-8',
            'Cache-Control': 'no-cache',
            'Connection': 'keep-alive'
        });

        if (hasTools && toolResults.length === 0) {
            // 第一轮：思考 + 请求调用 search_code
            sse(res, { choices: [{ delta: { reasoning_content: '先在前端代码里搜一下这个关键字。' } }] });
            sse(res, {
                choices: [{
                    delta: {
                        tool_calls: [{
                            index: 0, id: 'call_abc', type: 'function',
                            function: { name: 'search_code', arguments: '' }
                        }]
                    }
                }]
            });
            sse(res, {
                choices: [{
                    delta: {
                        tool_calls: [{
                            index: 0,
                            function: { arguments: '{"project":"backend","keyword":"OrderService","maxResults":5}' }
                        }]
                    }
                }]
            });
            sse(res, { choices: [{ delta: {}, finish_reason: 'tool_calls' }] });
        } else if (hasTools && toolResults.length === 1) {
            // 第二轮：再读一次文件
            sse(res, {
                choices: [{
                    delta: {
                        tool_calls: [{
                            index: 0, id: 'call_def', type: 'function',
                            function: { name: 'read_file', arguments: '{"project":"backend","path":"src/main/java/com/demo/OrderService.java","maxLines":30}' }
                        }]
                    }
                }]
            });
            sse(res, { choices: [{ delta: {}, finish_reason: 'tool_calls' }] });
        } else {
            const preview = toolResults.length ? String(toolResults[toolResults.length - 1].content).slice(0, 300) : '(没有工具结果)';
            const answer = [
                '# 结论',
                '',
                '订单创建时库存校验用的是**缓存中的库存**，而不是数据库实时库存，缓存未失效就会误判为“库存不足”。',
                '',
                '## 问题定位',
                '- `backend:src/main/java/com/demo/OrderService.java:12`',
                '',
                '## 根因分析',
                '`OrderService.createOrder` 直接读取 `stockCache`，缓存 TTL 为 5 分钟，',
                '而入库单审核只更新数据库、没有主动失效缓存，于是 PDA 上架时读到旧值。',
                '',
                '## 证据',
                '工具返回的片段：',
                '',
                '```text',
                preview,
                '```',
                '',
                '## 修复建议',
                '```java',
                '// 入库审核通过后主动失效缓存',
                'stockCache.evict(locationCode, skuCode);',
                '```',
                '影响面：仅库存查询路径。回归验证点：入库审核后立即在 PDA 上架应能成功。',
                '',
                '## 待确认',
                '- 缓存是本地 Caffeine 还是 Redis？这决定多实例部署时是否还要广播失效。',
                ''
            ].join('\n');
            const chunks = answer.match(/[\s\S]{1,24}/g) || [];
            chunks.forEach(function (c) {
                sse(res, { choices: [{ delta: { content: c } }] });
            });
            sse(res, { choices: [{ delta: {}, finish_reason: 'stop' }] });
            sse(res, { choices: [], usage: { prompt_tokens: 4321, completion_tokens: 512 } });
        }

        res.write('data: [DONE]\n\n');
        res.end();
    });
});

server.listen(PORT, '127.0.0.1', function () {
    console.log('[mock] OpenAI-compatible mock listening on http://127.0.0.1:' + PORT);
});
