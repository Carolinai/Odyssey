/**
 * wms-ask-bridge：wms-analyzer 的内核侧回答方（ADR 0007）。
 *
 * <p>内核里"向人提问"是一条 agent 作用域的瀑布式事件
 * （{@code user-questions/request}，由 {@code @deepseek-ai/dsh-user-questions} 这个 seam 派发，
 * 模型侧的 {@code ask_user_question} 工具由 {@code @deepseek-ai/dsh-tool-ask-user} 提供）。
 * 但 ACP 这条通道上**没有任何回答方**：{@code dsh-acp} 明确不做 elicitation，
 * acp profile 也不带 {@code tool-ask-user}。所以问题会以 {@code NO_PROVIDER} 收场 —— 除非有人接住它。
 * 这个插件就是那个"有人"，它把问题转给平台，等用户作答，再把答案还回 seam。
 *
 * <p>为什么根作用域注册就够了：seam 用 {@code scopeTarget(agent, agent)} 派发，
 * 而那个过滤器对"没有 scope 标签的 listener"直接放行（untagged listeners admitted globally），
 * 所以根上注册的 listener 一样收得到 agent 作用域的请求，路由信息从 {@code request.agent} 里取。
 * 这样就不需要挂钩 agent 生命周期、也不需要按 agent 维护一张注册表。
 *
 * <p>两条纪律：
 * <ul>
 *   <li><b>日志只走 stderr。</b>内核的 stdout 归 ACP 协议所有，往里写一行就会毁掉整条 JSON-RPC 流。</li>
 *   <li><b>不打印问题原文。</b>问题里可能带被分析仓库的上下文，与平台"工具参数全文只在 DEBUG"的口径一致，
 *       这里只记条数与会话号。</li>
 * </ul>
 *
 * @module wms-ask-bridge
 */

export const name = 'wms-ask-bridge';

/** 不依赖任何别的插件：只用宿主给的 ctx 与 Node 自带的 fetch。 */
export const inject = [];

const PREFIX = '[wms-ask-bridge]';

/** 等用户作答的上限（毫秒）。平台自己的兜底时长才是真正的闸门，这里只是"别永远挂着"。 */
const DEFAULT_TIMEOUT_MS = 600000;

/** 两次取答复之间的间隔。 */
const POLL_MS = 2000;

/** 答复体量的兜底上限：平台那边已经把作答收窄过（条数与每段长度都有上限），这里再挡一道。 */
const MAX_BODY_CHARS = 200000;

function log(message) {
  process.stderr.write(`${PREFIX} ${message}\n`);
}

/** 反查这次提问是哪一个内核会话：ACP 的 sessionId 就是 agent.session.id。 */
function sessionIdOf(request) {
  const agent = request === null || request === undefined ? undefined : request.agent;
  if (agent === undefined || agent === null) {
    return '';
  }
  const session = agent.session;
  if (session !== undefined && session !== null && typeof session.id === 'string') {
    return session.id;
  }
  return typeof agent.id === 'string' ? agent.id : '';
}

/**
 * 把问题转给平台并等回答。
 *
 * <p>平台**不阻塞**：第一次调用只把问题挂到页面上，回 {@code 202 Accepted}；这里每隔
 * {@link POLL_MS} 毫秒带着同一份请求再问一次，直到拿回 {@code 200} 的答复。
 * 于是"人能想多久"就只受这一头（内核那次工具调用）的时限约束 ——
 * 拿一次长响应挂着等是不行的：Node 的 {@code fetch} 默认 300 秒就超时了。
 *
 * <p>任何异常都抛出，让模型看到真实的失败，而不是一条编出来的答案。
 */
async function forward(endpoint, token, sessionId, questions, signal) {
  const timeoutMs = Number.parseInt(process.env.WMS_ASK_TIMEOUT_MS ?? '', 10);
  const body = JSON.stringify({ sessionId, questions });

  const headers = { 'Content-Type': 'application/json' };
  if (token !== '') {
    headers['X-Wms-Ask-Token'] = token;
  }

  // 时限与"这一轮被取消"两条都要能打断等待：前者防永久挂着，后者是用户点了停止。
  // 自己起定时器而不是用 AbortSignal.timeout：要能在拿到答复时把它清掉，
  // 别留一个几小时的定时器拖着内核进程。
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(),
    Number.isFinite(timeoutMs) ? timeoutMs : DEFAULT_TIMEOUT_MS);
  if (typeof timer.unref === 'function') {
    timer.unref();
  }
  let effective = controller.signal;
  try {
    if (signal !== undefined && signal !== null) {
      effective = AbortSignal.any([signal, controller.signal]);
    }
  } catch {
    // 宿主环境不支持 AbortSignal.any：退化成只有时限，行为依旧有界
  }

  try {
    for (;;) {
      const response = await fetch(endpoint, { method: 'POST', headers, body, signal: effective });
      const text = await response.text();
      if (response.status === 202) {
        // 还没人答。等一会儿再来 —— 期间用户可能作答，也可能这一轮被取消（下一个 fetch 会立刻抛）
        await sleep(POLL_MS);
        continue;
      }
      if (!response.ok) {
        const detail = text.length <= 200 ? text : `${text.slice(0, 200)}…`;
        throw new Error(`${PREFIX} 平台回答端点回了 HTTP ${response.status}：${detail}`);
      }
      if (text.length > MAX_BODY_CHARS) {
        throw new Error(`${PREFIX} 平台给的答复过大（${text.length} 字符）`);
      }

      let parsed;
      try {
        parsed = JSON.parse(text);
      } catch {
        throw new Error(`${PREFIX} 平台回答端点回的不是合法 JSON`);
      }
      if (parsed === null || typeof parsed !== 'object' || !Array.isArray(parsed.answers)) {
        throw new Error(`${PREFIX} 平台回答端点没有给出 answers 数组`);
      }
      return { answers: parsed.answers };
    }
  } finally {
    clearTimeout(timer);
  }
}

function sleep(ms) {
  return new Promise((resolve) => {
    setTimeout(resolve, ms);
  });
}

export function apply(ctx) {
  const endpoint = (process.env.WMS_ASK_ENDPOINT ?? '').trim();
  const token = (process.env.WMS_ASK_TOKEN ?? '').trim();

  if (endpoint === '') {
    // 明确失败而不是"编一条答复"：这个环境变量由平台在起内核时注入，
    // 为空只可能是平台没配上 —— 编出来的答案会被模型当成用户的话转述出去
    log('未配置 WMS_ASK_ENDPOINT：提问会以一条明确的失败收场，不会编答案');
  } else {
    log(`已挂载：提问将转给 ${endpoint}`);
  }

  const answer = async (request) => {
    const questions = Array.isArray(request?.questions) ? request.questions : [];
    const sessionId = sessionIdOf(request);
    const aborted = request?.signal?.aborted === true;
    // 正常路径只留这一行：它是"内核真的问到我们了"的唯一现场证据
    log(`收到提问请求：会话 ${sessionId === '' ? '(未知)' : sessionId}、问题 ${questions.length} 条、已取消 ${aborted}`);

    if (aborted) {
      throw new Error(`${PREFIX} 这一轮在用户作答前就被取消了`);
    }
    if (endpoint === '') {
      throw new Error(`${PREFIX} 平台回答端点没配置（WMS_ASK_ENDPOINT 为空），没法把问题交给用户`);
    }
    return forward(endpoint, token, sessionId, questions, request?.signal);
  };

  // 瀑布式事件：本处理器返回答案即结束这条链；返回 next() 则交给后面的回答方。
  ctx.on('user-questions/request', (request) => answer(request));
}
