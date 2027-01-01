package ireader.data.catalog.js

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * CommonJS + LNReader v3.0.0 runtime shim for JavaScriptCore (and unit tests).
 *
 * Unlike IReader's Kotlin/JS bundle format ([JsRuntimeHost]), LNReader plugins are
 * CommonJS modules (`exports.default`) that call `require(...)` for `@libs/` helpers,
 * `cheerio`, `htmlparser2`, `dayjs`, `urlencode`, and `qs`, and expose async
 * methods `popularNovels`, `searchNovels`, `parseNovel`, `parsePage`, and `parseChapter`.
 *
 * Network calls reuse [JsRuntimeHost]'s fetch queue so the iOS host fulfills them
 * via Ktor (with WKWebView fallback when Cloudflare blocks a GET request).
 */
object LnReaderRuntimeHost {
    private val json = Json { ignoreUnknownKeys = true }

    fun prelude(): String = JsRuntimeHost.prelude() + "\n" + COMMONJS_AND_PARSER_SHIM

    /**
     * Returns true when a downloaded plugin should run inside the isolated
     * LNReader CommonJS runtime instead of IReader's SourceRegistry bundle runtime.
     */
    fun isLnReaderPlugin(script: String, initFunction: String, repositoryType: String): Boolean {
        if (repositoryType.equals("LNREADER", ignoreCase = true)) return true
        if (initFunction.isNotBlank()) return false
        return script.contains("exports.default") || script.contains("module.exports")
    }

    /**
     * Wraps evaluation of an LNReader plugin script so `exports.default` or
     * `module.exports` is captured into `globalThis.__lnPlugin`.
     */
    fun bootstrapScript(): String = """
        var exports = {};
        var module = { exports: exports };
        globalThis.exports = exports;
        globalThis.module = module;
        globalThis.__lnPlugin = null;
        globalThis.__lnLastError = null;
    """.trimIndent()

    fun finalizeScript(): String = """
        (function() {
            var candidate = null;
            if (typeof module !== 'undefined' && module && module.exports) {
                if (module.exports.default) candidate = module.exports.default;
                else if (typeof module.exports === 'object' && (module.exports.popularNovels || module.exports.searchNovels || module.exports.parseNovel)) candidate = module.exports;
                else if (typeof module.exports === 'function') candidate = new module.exports();
            }
            if (!candidate && typeof exports !== 'undefined' && exports) {
                if (exports.default) candidate = exports.default;
                else if (exports.popularNovels || exports.searchNovels || exports.parseNovel) candidate = exports;
            }
            if (typeof candidate === 'function') {
                try { candidate = new candidate(); } catch (e) { globalThis.__lnLastError = String(e && e.message || e); }
            }
            globalThis.__lnPlugin = candidate;
            if (!candidate) {
                globalThis.__lnLastError = globalThis.__lnLastError || 'LNReader plugin did not export a valid plugin instance';
            }
            return !!candidate;
        })();
    """.trimIndent()

    fun searchCall(query: String, page: Int, showLatest: Boolean): String {
        val queryJs = jsString(query)
        val latestJs = if (showLatest) "true" else "false"
        return invoke("""
            (function() {
                var p = globalThis.__lnPlugin;
                if (!p) throw new Error(globalThis.__lnLastError || 'LNReader plugin not loaded');
                var q = $queryJs;
                var pg = $page;
                var promise;
                if (q && typeof p.searchNovels === 'function') {
                    promise = p.searchNovels(q, pg);
                } else if (typeof p.popularNovels === 'function') {
                    var defaultFilters = {};
                    if (p.filters && typeof p.filters === 'object') {
                        for (var fk in p.filters) {
                            if (Object.prototype.hasOwnProperty.call(p.filters, fk) && p.filters[fk]) {
                                defaultFilters[fk] = { value: p.filters[fk].value, type: p.filters[fk].type };
                            }
                        }
                    }
                    promise = p.popularNovels(pg, { showLatestNovels: $latestJs, filters: defaultFilters });
                } else {
                    throw new Error('Plugin does not implement popularNovels/searchNovels');
                }
                return Promise.resolve(promise).then(function(list) {
                    var items = Array.isArray(list) ? list : [];
                    var mangas = items.map(function(n) { return globalThis.__lnAdaptNovel(p, n); }).filter(function(m) { return !!m.key; });
                    return { mangas: mangas, hasNextPage: mangas.length > 0 };
                });
            })()
        """.trimIndent())
    }

    fun detailsCall(mangaJson: String): String {
        val mangaJs = jsString(mangaJson)
        return invoke("""
            (function() {
                var p = globalThis.__lnPlugin;
                if (!p) throw new Error(globalThis.__lnLastError || 'LNReader plugin not loaded');
                var input = JSON.parse($mangaJs);
                if (typeof p.parseNovel !== 'function') return input;
                return Promise.resolve(p.parseNovel(globalThis.__lnToPluginPath(p, input.key))).then(function(n) {
                    return globalThis.__lnAdaptDetails(p, input, n || {});
                });
            })()
        """.trimIndent())
    }

    fun chaptersCall(mangaJson: String): String {
        val mangaJs = jsString(mangaJson)
        return invoke("""
            (function() {
                var p = globalThis.__lnPlugin;
                if (!p) throw new Error(globalThis.__lnLastError || 'LNReader plugin not loaded');
                var input = JSON.parse($mangaJs);
                if (typeof p.parseNovel !== 'function') return [];
                var novelPath = globalThis.__lnToPluginPath(p, input.key);
                return Promise.resolve(p.parseNovel(novelPath)).then(function(n) {
                    var novel = n || {};
                    var initial = Array.isArray(novel.chapters) ? novel.chapters.slice() : [];
                    var totalPages = Number(novel.totalPages || 0);
                    if (!totalPages || totalPages < 1 || typeof p.parsePage !== 'function') {
                        return initial.map(function(c, idx) { return globalThis.__lnAdaptChapter(p, c, idx); }).filter(function(c) { return !!c.key; });
                    }
                    var startPage = initial.length > 0 ? 2 : 1;
                    var maxPage = Math.min(totalPages, 100);
                    var chain = Promise.resolve(initial);
                    for (var pg = startPage; pg <= maxPage; pg++) {
                        (function(pageNum) {
                            chain = chain.then(function(acc) {
                                return Promise.resolve(p.parsePage(novelPath, String(pageNum))).then(function(res) {
                                    var ch = res && Array.isArray(res.chapters) ? res.chapters : [];
                                    return acc.concat(ch);
                                });
                            });
                        })(pg);
                    }
                    return chain.then(function(all) {
                        return all.map(function(c, idx) { return globalThis.__lnAdaptChapter(p, c, idx); }).filter(function(c) { return !!c.key; });
                    });
                });
            })()
        """.trimIndent())
    }

    fun contentCall(chapterJson: String): String {
        val chapterJs = jsString(chapterJson)
        return invoke("""
            (function() {
                var p = globalThis.__lnPlugin;
                if (!p) throw new Error(globalThis.__lnLastError || 'LNReader plugin not loaded');
                var input = JSON.parse($chapterJs);
                if (typeof p.parseChapter !== 'function') return [];
                return Promise.resolve(p.parseChapter(globalThis.__lnToPluginPath(p, input.key))).then(function(html) {
                    return globalThis.__lnHtmlToPages(html || '');
                });
            })()
        """.trimIndent())
    }

    fun readError(): String = "globalThis.__lnLastError"

    fun resetError(): String = "globalThis.__lnLastError = null;"

    /**
     * Wraps a call so both thrown exceptions and rejected promises populate
     * `globalThis.__lnLastError` and store a sentinel marker rather than silently
     * pretending the source returned empty results.
     */
    private fun invoke(expression: String): String = """
        (function() {
            globalThis.__lnLastError = null;
            function store(value) {
                if (typeof value === 'string') globalThis.__ireaderResult = value;
                else {
                    try { globalThis.__ireaderResult = JSON.stringify(value); }
                    catch (e) { globalThis.__ireaderResult = '[]'; }
                }
            }
            function fail(err) {
                var msg = (err && err.message) ? String(err.message) : String(err || 'Unknown JS error');
                globalThis.__lnLastError = msg;
                globalThis.__ireaderResult = JSON.stringify({ __ireaderError: msg });
            }
            try {
                var pending = $expression;
                if (pending && typeof pending.then === 'function') {
                    pending.then(store, fail);
                } else {
                    store(pending == null ? [] : pending);
                }
            } catch (e) {
                fail(e);
            }
        })();
    """.trimIndent()

    private fun jsString(value: String): String = json.encodeToString(value)

    private val COMMONJS_AND_PARSER_SHIM: String = """
        (function() {
            var console = globalThis.console || { log: function() {}, warn: function() {}, error: function() {} };
            globalThis.console = console;

            if (typeof globalThis.URLSearchParams !== 'function') {
                function URLSearchParamsPolyfill(init) {
                    this._pairs = [];
                    if (typeof init === 'string') {
                        var s = init.charAt(0) === '?' ? init.slice(1) : init;
                        if (s) {
                            s.split('&').forEach(function(part) {
                                if (!part) return;
                                var idx = part.indexOf('=');
                                var k = idx === -1 ? part : part.slice(0, idx);
                                var v = idx === -1 ? '' : part.slice(idx + 1);
                                this._pairs.push([decodeURIComponent(k.replace(/\+/g, ' ')), decodeURIComponent(v.replace(/\+/g, ' '))]);
                            }, this);
                        }
                    } else if (Array.isArray(init)) {
                        for (var i = 0; i < init.length; i++) {
                            if (init[i] && init[i].length >= 2) this._pairs.push([String(init[i][0]), String(init[i][1])]);
                        }
                    } else if (init && typeof init === 'object') {
                        for (var key in init) {
                            if (Object.prototype.hasOwnProperty.call(init, key)) this._pairs.push([String(key), String(init[key])]);
                        }
                    }
                }
                URLSearchParamsPolyfill.prototype.append = function(k, v) { this._pairs.push([String(k), String(v)]); };
                URLSearchParamsPolyfill.prototype.set = function(k, v) {
                    var ks = String(k), vs = String(v), replaced = false, next = [];
                    for (var i = 0; i < this._pairs.length; i++) {
                        if (this._pairs[i][0] === ks) {
                            if (!replaced) { next.push([ks, vs]); replaced = true; }
                        } else next.push(this._pairs[i]);
                    }
                    if (!replaced) next.push([ks, vs]);
                    this._pairs = next;
                };
                URLSearchParamsPolyfill.prototype.get = function(k) {
                    var ks = String(k);
                    for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === ks) return this._pairs[i][1];
                    return null;
                };
                URLSearchParamsPolyfill.prototype.getAll = function(k) {
                    var ks = String(k), out = [];
                    for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === ks) out.push(this._pairs[i][1]);
                    return out;
                };
                URLSearchParamsPolyfill.prototype.has = function(k) { return this.get(k) !== null; };
                URLSearchParamsPolyfill.prototype['delete'] = function(k) {
                    var ks = String(k);
                    this._pairs = this._pairs.filter(function(p) { return p[0] !== ks; });
                };
                URLSearchParamsPolyfill.prototype.forEach = function(fn, thisArg) {
                    for (var i = 0; i < this._pairs.length; i++) fn.call(thisArg, this._pairs[i][1], this._pairs[i][0], this);
                };
                URLSearchParamsPolyfill.prototype.keys = function() { return this._pairs.map(function(p) { return p[0]; }); };
                URLSearchParamsPolyfill.prototype.values = function() { return this._pairs.map(function(p) { return p[1]; }); };
                URLSearchParamsPolyfill.prototype.entries = function() { return this._pairs.slice(); };
                URLSearchParamsPolyfill.prototype.toString = function() {
                    return this._pairs.map(function(p) {
                        return encodeURIComponent(p[0]) + '=' + encodeURIComponent(p[1]);
                    }).join('&');
                };
                globalThis.URLSearchParams = URLSearchParamsPolyfill;
            }

            if (typeof globalThis.URL !== 'function') {
                globalThis.URL = function(input, base) {
                    var raw = String(input || '');
                    if (base && !/^https?:\/\//i.test(raw)) {
                        var b = String(base);
                        var originMatch = b.match(/^(https?:\/\/[^/?#]+)/i);
                        var originBase = originMatch ? originMatch[1] : b.replace(/\/+$/, '');
                        raw = raw.charAt(0) === '/' ? originBase + raw : originBase + '/' + raw.replace(/^\/+/, '');
                    }
                    var m = raw.match(/^(https?:)\/\/([^/?#]+)([^?#]*)(\?[^#]*)?(#.*)?$/i);
                    this.protocol = m ? m[1].toLowerCase() : '';
                    this.host = m ? m[2] : '';
                    this.hostname = this.host.split(':')[0];
                    this.origin = m ? (this.protocol + '//' + this.host) : '';
                    this.pathname = m ? (m[3] || '/') : raw;
                    this.search = m && m[4] ? m[4] : '';
                    this.hash = m && m[5] ? m[5] : '';
                    this.searchParams = new globalThis.URLSearchParams(this.search);
                    this.href = raw;
                    this.toString = function() {
                        var q = this.searchParams.toString();
                        return this.origin ? (this.origin + this.pathname + (q ? '?' + q : '') + this.hash) : this.href;
                    };
                };
            }

            if (typeof globalThis.atob !== 'function') {
                var B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=';
                globalThis.atob = function(input) {
                    var str = String(input || '').replace(/=+$/, '');
                    var out = '';
                    for (var bc = 0, bs = 0, buffer, i = 0; (buffer = str.charAt(i++)); ) {
                        buffer = B64.indexOf(buffer);
                        if (~buffer) {
                            bs = bc % 4 ? bs * 64 + buffer : buffer;
                            if (bc++ % 4) out += String.fromCharCode(255 & (bs >> ((-2 * bc) & 6)));
                        }
                    }
                    return out;
                };
            }

            var ENTITIES = {
                amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: ' ',
                ndash: '\u2013', mdash: '\u2014', hellip: '\u2026',
                lsquo: '\u2018', rsquo: '\u2019', ldquo: '\u201C', rdquo: '\u201D',
                copy: '\u00A9', reg: '\u00AE', trade: '\u2122', times: '\u00D7'
            };
            function decodeEntities(str) {
                if (!str || str.indexOf('&') === -1) return str || '';
                return String(str).replace(/&(#x[0-9a-fA-F]+|#\d+|[a-zA-Z]+);/g, function(m, e) {
                    if (e.charAt(0) === '#') {
                        var code = e.charAt(1) === 'x' || e.charAt(1) === 'X'
                            ? parseInt(e.slice(2), 16)
                            : parseInt(e.slice(1), 10);
                        if (!isNaN(code)) {
                            try { return String.fromCodePoint(code); } catch (_) { return String.fromCharCode(code); }
                        }
                        return m;
                    }
                    var lower = e.toLowerCase();
                    return ENTITIES.hasOwnProperty(lower) ? ENTITIES[lower] : m;
                });
            }
            globalThis.__lnDecodeEntities = decodeEntities;

            var VOID_TAGS = {
                area: 1, base: 1, br: 1, col: 1, embed: 1, hr: 1, img: 1,
                input: 1, link: 1, meta: 1, param: 1, source: 1, track: 1, wbr: 1
            };
            var RAW_TEXT_TAGS = { script: 1, style: 1 };

            function parseAttributes(raw) {
                var attrs = {};
                if (!raw) return attrs;
                var re = /([a-zA-Z_:][-a-zA-Z0-9_:.]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?/g;
                var m;
                while ((m = re.exec(raw)) !== null) {
                    var k = m[1].toLowerCase();
                    var v = m[2] !== undefined ? m[2] : (m[3] !== undefined ? m[3] : (m[4] !== undefined ? m[4] : ''));
                    attrs[k] = decodeEntities(v);
                }
                return attrs;
            }

            // Streaming HTML parser compatible with htmlparser2.Parser used by LNReader v3 plugins.
            function HtmlParser(handlers, options) {
                this.handlers = handlers || {};
                this.options = options || {};
                this.buffer = '';
                this._paused = false;
            }
            HtmlParser.prototype.isVoidElement = function(name) {
                return !!VOID_TAGS[String(name || '').toLowerCase()];
            };
            HtmlParser.prototype.pause = function() {
                this._paused = true;
            };
            HtmlParser.prototype.resume = function() {
                this._paused = false;
            };
            HtmlParser.prototype.write = function(chunk) {
                if (chunk) this.buffer += String(chunk);
            };
            HtmlParser.prototype.end = function(chunk) {
                if (chunk) this.buffer += String(chunk);
                var html = this.buffer;
                this.buffer = '';
                this._paused = false;
                var h = this.handlers;
                var len = html.length;
                var i = 0;
                var lower = html.toLowerCase();
                while (i < len && !this._paused) {
                    var lt = html.indexOf('<', i);
                    if (lt === -1) {
                        if (h.ontext) h.ontext(decodeEntities(html.slice(i)));
                        break;
                    }
                    if (lt > i && h.ontext) {
                        h.ontext(decodeEntities(html.slice(i, lt)));
                        if (this._paused) break;
                    }
                    if (lower.slice(lt, lt + 4) === '<!--') {
                        var ce = html.indexOf('-->', lt + 4);
                        var commentEnd = ce === -1 ? len : ce;
                        if (h.oncomment) h.oncomment(html.slice(lt + 4, commentEnd));
                        i = ce === -1 ? len : ce + 3;
                        continue;
                    }
                    if (lower.slice(lt, lt + 9) === '<!doctype' || html.charAt(lt + 1) === '!' || html.charAt(lt + 1) === '?') {
                        var de = html.indexOf('>', lt + 2);
                        i = de === -1 ? len : de + 1;
                        continue;
                    }
                    var gt = html.indexOf('>', lt + 1);
                    if (gt === -1) {
                        if (h.ontext) h.ontext(decodeEntities(html.slice(lt)));
                        break;
                    }
                    var tagContent = html.slice(lt + 1, gt);
                    if (tagContent.charAt(0) === '/') {
                        var closeName = tagContent.slice(1).trim().toLowerCase().split(/\s+/)[0];
                        if (closeName && h.onclosetag) h.onclosetag(closeName);
                        i = gt + 1;
                        continue;
                    }
                    var selfClosing = tagContent.charAt(tagContent.length - 1) === '/';
                    if (selfClosing) tagContent = tagContent.slice(0, -1);
                    var spaceIdx = tagContent.search(/\s/);
                    var tagName = (spaceIdx === -1 ? tagContent : tagContent.slice(0, spaceIdx)).toLowerCase();
                    if (!/^[a-z][a-z0-9:-]*$/.test(tagName)) {
                        if (h.ontext) h.ontext('<');
                        i = lt + 1;
                        continue;
                    }
                    var attrStr = spaceIdx === -1 ? '' : tagContent.slice(spaceIdx + 1);
                    var attrs = parseAttributes(attrStr);
                    if (h.onopentag) h.onopentag(tagName, attrs);
                    if (this._paused) break;
                    i = gt + 1;
                    if (VOID_TAGS[tagName] || selfClosing) {
                        if (h.onclosetag) h.onclosetag(tagName, true);
                    } else if (RAW_TEXT_TAGS[tagName]) {
                        var closeToken = '</' + tagName;
                        var closePos = lower.indexOf(closeToken, i);
                        if (closePos !== -1) {
                            if (h.ontext) h.ontext(html.slice(i, closePos));
                            var closeGt = html.indexOf('>', closePos + closeToken.length);
                            if (h.onclosetag) h.onclosetag(tagName);
                            i = closeGt === -1 ? len : closeGt + 1;
                        }
                    }
                }
                if (h.onend) h.onend();
            };
            HtmlParser.prototype.parseComplete = function(html) {
                this.write(html);
                this.end();
            };

            // Minimal DOM + CSS selector engine for cheerio.load()
            function buildDom(html) {
                var root = { type: 'root', name: null, attrs: {}, children: [], parent: null };
                var stack = [root];
                var parser = new HtmlParser({
                    onopentag: function(name, attrs) {
                        var node = { type: 'tag', name: name, attrs: attrs || {}, children: [], parent: stack[stack.length - 1] };
                        stack[stack.length - 1].children.push(node);
                        stack.push(node);
                    },
                    ontext: function(text) {
                        if (!text) return;
                        var parent = stack[stack.length - 1];
                        parent.children.push({ type: 'text', data: text, parent: parent });
                    },
                    onclosetag: function(name) {
                        for (var k = stack.length - 1; k > 0; k--) {
                            if (stack[k].name === name) {
                                stack.length = k;
                                return;
                            }
                        }
                    }
                });
                parser.parseComplete(String(html || ''));
                return root;
            }

            function nodeText(node) {
                if (!node) return '';
                if (node.type === 'text') return node.data;
                if (node.name === 'script' || node.name === 'style') return '';
                var out = '';
                for (var i = 0; i < node.children.length; i++) out += nodeText(node.children[i]);
                return out;
            }

            function escapeAttr(v) {
                return String(v).replace(/&/g, '&amp;').replace(/"/g, '&quot;');
            }
            function escapeHtml(v) {
                return String(v).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
            }
            function outerHtml(node) {
                if (!node) return '';
                if (node.type === 'text') return escapeHtml(node.data);
                if (node.type === 'root') return innerHtml(node);
                var attrs = '';
                for (var k in node.attrs) {
                    if (Object.prototype.hasOwnProperty.call(node.attrs, k)) {
                        attrs += ' ' + k + '="' + escapeAttr(node.attrs[k]) + '"';
                    }
                }
                if (VOID_TAGS[node.name]) return '<' + node.name + attrs + '>';
                return '<' + node.name + attrs + '>' + innerHtml(node) + '</' + node.name + '>';
            }
            function innerHtml(node) {
                if (!node || !node.children) return '';
                var out = '';
                for (var i = 0; i < node.children.length; i++) out += outerHtml(node.children[i]);
                return out;
            }

            function splitSelectors(sel) {
                var parts = [];
                var cur = '';
                var depth = 0;
                var quote = null;
                for (var i = 0; i < sel.length; i++) {
                    var ch = sel.charAt(i);
                    if (quote) {
                        cur += ch;
                        if (ch === quote) quote = null;
                    } else if (ch === '"' || ch === "'") {
                        quote = ch;
                        cur += ch;
                    } else if (ch === '[' || ch === '(') {
                        depth++;
                        cur += ch;
                    } else if (ch === ']' || ch === ')') {
                        depth = Math.max(0, depth - 1);
                        cur += ch;
                    } else if (ch === ',' && depth === 0) {
                        if (cur.trim()) parts.push(cur.trim());
                        cur = '';
                    } else {
                        cur += ch;
                    }
                }
                if (cur.trim()) parts.push(cur.trim());
                return parts;
            }

            function tokenizeCombinators(sel) {
                var tokens = [];
                var cur = '';
                var depth = 0;
                var quote = null;
                var pendingComb = ' ';
                for (var i = 0; i < sel.length; i++) {
                    var ch = sel.charAt(i);
                    if (quote) {
                        cur += ch;
                        if (ch === quote) quote = null;
                    } else if (ch === '"' || ch === "'") {
                        quote = ch;
                        cur += ch;
                    } else if (ch === '[' || ch === '(') {
                        depth++;
                        cur += ch;
                    } else if (ch === ']' || ch === ')') {
                        depth = Math.max(0, depth - 1);
                        cur += ch;
                    } else if (depth === 0 && (ch === '>' || ch === '+' || ch === '~')) {
                        if (cur.trim()) tokens.push({ part: cur.trim(), comb: pendingComb });
                        cur = '';
                        pendingComb = ch;
                    } else if (depth === 0 && /\s/.test(ch)) {
                        if (cur.trim()) {
                            tokens.push({ part: cur.trim(), comb: pendingComb });
                            cur = '';
                            pendingComb = ' ';
                        }
                    } else {
                        cur += ch;
                    }
                }
                if (cur.trim()) tokens.push({ part: cur.trim(), comb: pendingComb });
                if (tokens.length > 0) tokens[0].comb = '';
                return tokens;
            }

            function matchesSimple(node, simple) {
                if (!node || node.type !== 'tag') return false;
                if (simple === '*') return true;
                var rest = simple;
                // :not(...)
                rest = rest.replace(/:not\(([^)]+)\)/g, function(_, inner) {
                    if (matchesSimple(node, inner.trim())) rest = '__FAIL__';
                    return '';
                });
                if (rest === '__FAIL__') return false;

                // Attribute selectors
                var attrRe = /\[([^\]]+)\]/g;
                var am;
                while ((am = attrRe.exec(rest)) !== null) {
                    var expr = am[1].trim();
                    var m = expr.match(/^([a-zA-Z_:][-a-zA-Z0-9_:.]*)(?:([*^$~|]?=)(?:"([^"]*)"|'([^']*)'|(.*)))?$/);
                    if (!m) return false;
                    var ak = m[1].toLowerCase();
                    var op = m[2];
                    var av = m[3] !== undefined ? m[3] : (m[4] !== undefined ? m[4] : (m[5] || '').trim());
                    var has = Object.prototype.hasOwnProperty.call(node.attrs, ak);
                    if (!has) return false;
                    var actual = String(node.attrs[ak]);
                    if (op === '=' && actual !== av) return false;
                    if (op === '*=' && actual.indexOf(av) === -1) return false;
                    if (op === '^=' && actual.indexOf(av) !== 0) return false;
                    if (op === '$=' && actual.slice(-av.length) !== av) return false;
                    if (op === '~=' && actual.split(/\s+/).indexOf(av) === -1) return false;
                }
                rest = rest.replace(/\[[^\]]+\]/g, '');

                // Pseudos
                var pseudoRe = /:([a-z-]+)(?:\(([^)]*)\))?/g;
                var pm;
                while ((pm = pseudoRe.exec(rest)) !== null) {
                    var pname = pm[1];
                    var parg = pm[2];
                    var sibs = node.parent ? node.parent.children.filter(function(c) { return c.type === 'tag'; }) : [];
                    var idx = sibs.indexOf(node);
                    if (pname === 'first-child' && idx !== 0) return false;
                    if (pname === 'last-child' && idx !== sibs.length - 1) return false;
                    if (pname === 'nth-child') {
                        var target = parseInt(parg, 10);
                        if (!isNaN(target) && idx + 1 !== target) return false;
                    }
                    if (pname === 'first-of-type') {
                        var ofType = sibs.filter(function(c) { return c.name === node.name; });
                        if (ofType.indexOf(node) !== 0) return false;
                    }
                    if (pname === 'last-of-type') {
                        var ofType2 = sibs.filter(function(c) { return c.name === node.name; });
                        if (ofType2.indexOf(node) !== ofType2.length - 1) return false;
                    }
                    if (pname === 'nth-of-type') {
                        var ofType3 = sibs.filter(function(c) { return c.name === node.name; });
                        var t3 = parseInt(parg, 10);
                        if (!isNaN(t3) && ofType3.indexOf(node) + 1 !== t3) return false;
                    }
                    if (pname === 'contains' && parg) {
                        var needle = parg.trim().replace(/^["']|["']$/g, '');
                        if (nodeText(node).indexOf(needle) === -1) return false;
                    }
                }
                rest = rest.replace(/:[a-z-]+(?:\([^)]*\))?/g, '');

                // IDs
                var idRe = /#([a-zA-Z0-9_-]+)/g;
                var im;
                while ((im = idRe.exec(rest)) !== null) {
                    if (node.attrs.id !== im[1]) return false;
                }
                rest = rest.replace(/#[a-zA-Z0-9_-]+/g, '');

                // Classes
                var clsRe = /\.([a-zA-Z0-9_-]+)/g;
                var cm;
                var nodeClasses = (node.attrs['class'] || '').split(/\s+/).filter(Boolean);
                while ((cm = clsRe.exec(rest)) !== null) {
                    if (nodeClasses.indexOf(cm[1]) === -1) return false;
                }
                rest = rest.replace(/\.[a-zA-Z0-9_-]+/g, '');

                // Tag
                var tag = rest.trim().toLowerCase();
                if (tag && tag !== '*' && node.name !== tag) return false;
                return true;
            }

            function descendants(node, out) {
                if (!node || !node.children) return;
                for (var i = 0; i < node.children.length; i++) {
                    var c = node.children[i];
                    if (c.type === 'tag') {
                        out.push(c);
                        descendants(c, out);
                    }
                }
            }

            function unique(nodes) {
                var out = [];
                for (var i = 0; i < nodes.length; i++) {
                    if (out.indexOf(nodes[i]) === -1) out.push(nodes[i]);
                }
                return out;
            }

            function queryFrom(roots, selector) {
                if (!selector || typeof selector !== 'string') return [];
                var groups = splitSelectors(selector);
                var result = [];
                for (var g = 0; g < groups.length; g++) {
                    var tokens = tokenizeCombinators(groups[g]);
                    if (!tokens.length) continue;
                    var current = [];
                    for (var r = 0; r < roots.length; r++) descendants(roots[r], current);
                    current = current.filter(function(n) { return matchesSimple(n, tokens[0].part); });
                    for (var t = 1; t < tokens.length; t++) {
                        var tok = tokens[t];
                        var next = [];
                        for (var c = 0; c < current.length; c++) {
                            var base = current[c];
                            if (tok.comb === ' ') {
                                var ds = [];
                                descendants(base, ds);
                                for (var d = 0; d < ds.length; d++) if (matchesSimple(ds[d], tok.part)) next.push(ds[d]);
                            } else if (tok.comb === '>') {
                                for (var k = 0; k < base.children.length; k++) {
                                    var ch = base.children[k];
                                    if (ch.type === 'tag' && matchesSimple(ch, tok.part)) next.push(ch);
                                }
                            } else if (tok.comb === '+' || tok.comb === '~') {
                                var sibs = base.parent ? base.parent.children : [];
                                var pos = sibs.indexOf(base);
                                for (var s = pos + 1; s < sibs.length; s++) {
                                    var sn = sibs[s];
                                    if (sn.type === 'tag') {
                                        if (matchesSimple(sn, tok.part)) next.push(sn);
                                        if (tok.comb === '+') break;
                                    }
                                }
                            }
                        }
                        current = unique(next);
                    }
                    result = result.concat(current);
                }
                return unique(result);
            }

            function makeWrapper(nodes, root) {
                var w = { length: nodes.length };
                for (var i = 0; i < nodes.length; i++) w[i] = nodes[i];
                w.find = function(sel) { return makeWrapper(queryFrom(nodes, sel), root); };
                w.text = function() {
                    var out = '';
                    for (var i = 0; i < nodes.length; i++) out += nodeText(nodes[i]);
                    return out;
                };
                w.html = function() { return nodes.length ? innerHtml(nodes[0]) : null; };
                w.attr = function(name) {
                    if (!nodes.length || !name) return undefined;
                    var key = String(name).toLowerCase();
                    return Object.prototype.hasOwnProperty.call(nodes[0].attrs, key) ? nodes[0].attrs[key] : undefined;
                };
                w.hasClass = function(cls) {
                    if (!nodes.length) return false;
                    return (nodes[0].attrs['class'] || '').split(/\s+/).indexOf(cls) !== -1;
                };
                w.each = function(fn) {
                    for (var i = 0; i < nodes.length; i++) {
                        if (fn.call(nodes[i], i, nodes[i]) === false) break;
                    }
                    return w;
                };
                w.map = function(fn) {
                    var arr = [];
                    for (var i = 0; i < nodes.length; i++) {
                        var v = fn.call(nodes[i], i, nodes[i]);
                        if (v !== null && v !== undefined) arr.push(v);
                    }
                    return {
                        length: arr.length,
                        get: function(idx) { return idx === undefined ? arr : arr[idx]; },
                        toArray: function() { return arr.slice(); }
                    };
                };
                w.filter = function(pred) {
                    var out = [];
                    for (var i = 0; i < nodes.length; i++) {
                        var ok = typeof pred === 'function' ? pred.call(nodes[i], i, nodes[i]) : matchesSimple(nodes[i], pred);
                        if (ok) out.push(nodes[i]);
                    }
                    return makeWrapper(out, root);
                };
                w.first = function() { return makeWrapper(nodes.length ? [nodes[0]] : [], root); };
                w.last = function() { return makeWrapper(nodes.length ? [nodes[nodes.length - 1]] : [], root); };
                w.eq = function(i) {
                    var idx = i < 0 ? nodes.length + i : i;
                    return makeWrapper(nodes[idx] ? [nodes[idx]] : [], root);
                };
                w.slice = function(a, b) { return makeWrapper(nodes.slice(a, b), root); };
                w.get = function(i) { return i === undefined ? nodes.slice() : nodes[i]; };
                w.toArray = function() { return nodes.slice(); };
                w.parent = function() {
                    var out = [];
                    for (var i = 0; i < nodes.length; i++) if (nodes[i].parent && nodes[i].parent.type === 'tag') out.push(nodes[i].parent);
                    return makeWrapper(unique(out), root);
                };
                w.children = function(sel) {
                    var out = [];
                    for (var i = 0; i < nodes.length; i++) {
                        for (var k = 0; k < nodes[i].children.length; k++) {
                            var ch = nodes[i].children[k];
                            if (ch.type === 'tag' && (!sel || matchesSimple(ch, sel))) out.push(ch);
                        }
                    }
                    return makeWrapper(unique(out), root);
                };
                w.next = function(sel) {
                    var out = [];
                    for (var i = 0; i < nodes.length; i++) {
                        var sibs = nodes[i].parent ? nodes[i].parent.children : [];
                        for (var k = sibs.indexOf(nodes[i]) + 1; k < sibs.length; k++) {
                            if (sibs[k].type === 'tag') {
                                if (!sel || matchesSimple(sibs[k], sel)) out.push(sibs[k]);
                                break;
                            }
                        }
                    }
                    return makeWrapper(unique(out), root);
                };
                w.prev = function(sel) {
                    var out = [];
                    for (var i = 0; i < nodes.length; i++) {
                        var sibs = nodes[i].parent ? nodes[i].parent.children : [];
                        for (var k = sibs.indexOf(nodes[i]) - 1; k >= 0; k--) {
                            if (sibs[k].type === 'tag') {
                                if (!sel || matchesSimple(sibs[k], sel)) out.push(sibs[k]);
                                break;
                            }
                        }
                    }
                    return makeWrapper(unique(out), root);
                };
                w.remove = function() {
                    for (var i = 0; i < nodes.length; i++) {
                        var p = nodes[i].parent;
                        if (p && p.children) {
                            var idx = p.children.indexOf(nodes[i]);
                            if (idx !== -1) p.children.splice(idx, 1);
                        }
                    }
                    return w;
                };
                w.append = function(child) {
                    if (nodes.length && typeof child === 'string') {
                        var frag = buildDom(child);
                        for (var k = 0; k < frag.children.length; k++) {
                            frag.children[k].parent = nodes[0];
                            nodes[0].children.push(frag.children[k]);
                        }
                    }
                    return w;
                };
                w.contents = function() {
                    var out = [];
                    for (var i = 0; i < nodes.length; i++) out = out.concat(nodes[i].children);
                    return makeWrapper(out, root);
                };
                w.prop = w.attr;
                w.data = function(k) { return w.attr('data-' + k); };
                return w;
            }

            function cheerioLoad(html) {
                var root = buildDom(html);
                var $ = function(sel, ctx) {
                    if (!sel) return makeWrapper([], root);
                    if (typeof sel === 'object') {
                        if (sel.type) return makeWrapper([sel], root);
                        if (sel.length !== undefined) return makeWrapper(Array.prototype.slice.call(sel), root);
                        return makeWrapper([], root);
                    }
                    var trimmed = String(sel).trim();
                    if (trimmed.charAt(0) === '<') {
                        var frag = buildDom(trimmed);
                        return makeWrapper(frag.children.filter(function(c) { return c.type === 'tag'; }), root);
                    }
                    var roots = ctx ? (ctx.type ? [ctx] : queryFrom([root], String(ctx))) : [root];
                    return makeWrapper(queryFrom(roots, trimmed), root);
                };
                $.html = function(el) {
                    if (el && el.type) return outerHtml(el);
                    if (el && el[0] && el[0].type) return outerHtml(el[0]);
                    return innerHtml(root);
                };
                $.text = function(el) {
                    if (el && el.type) return nodeText(el);
                    return nodeText(root);
                };
                $.root = function() { return makeWrapper([root], root); };
                return $;
            }

            var modules = {};
            modules['@libs/fetch'] = {
                fetchApi: function(url, options) { return fetch(url, options); },
                fetchText: function(url, options) {
                    return fetch(url, options).then(function(r) { return r.text(); });
                },
                fetchFile: function(url, options) {
                    return fetch(url, options).then(function(r) { return r.text(); });
                },
                fetchProto: function() { return Promise.reject(new Error('fetchProto not supported on iOS')); }
            };
            modules['@libs/filterInputs'] = {
                FilterTypes: {
                    Picker: 'Picker',
                    Text: 'Text',
                    TextInput: 'Text',
                    Switch: 'Switch',
                    Checkbox: 'Checkbox',
                    CheckboxGroup: 'Checkbox',
                    ExcludableCheckbox: 'ExcludableCheckbox',
                    ExcludableCheckboxGroup: 'XCheckbox',
                    TriState: 'TriState',
                    Sort: 'Sort',
                    Title: 'Title'
                }
            };
            modules['@libs/defaultCover'] = { defaultCover: '' };
            modules['@libs/novelStatus'] = {
                NovelStatus: {
                    Unknown: 'Unknown',
                    Ongoing: 'Ongoing',
                    Completed: 'Completed',
                    Licensed: 'Licensed',
                    PublishingFinished: 'Publishing Finished',
                    Cancelled: 'Cancelled',
                    OnHiatus: 'On Hiatus'
                }
            };
            modules['@libs/isAbsoluteUrl'] = {
                isUrlAbsolute: function(url) {
                    return !!url && (url.indexOf('http://') === 0 || url.indexOf('https://') === 0 || url.indexOf('//') === 0);
                }
            };
            (function() {
                var mem = {};
                var kv = {
                    set: function(k, v) { mem[k] = v; },
                    get: function(k) { return mem.hasOwnProperty(k) ? mem[k] : null; },
                    'delete': function(k) { delete mem[k]; },
                    clearAll: function() { mem = {}; },
                    getAllKeys: function() { return Object.keys(mem); }
                };
                var ws = {
                    setItem: function(k, v) { mem[k] = String(v); },
                    getItem: function(k) { return mem.hasOwnProperty(k) ? mem[k] : null; },
                    removeItem: function(k) { delete mem[k]; },
                    clear: function() { mem = {}; }
                };
                modules['@libs/storage'] = { storage: kv, localStorage: ws, sessionStorage: ws };
            })();
            (function() {
                var PluginError = {
                    Captcha: 'Captcha error, please open in webview',
                    Cloudflare: 'Cloudflare is blocking requests. Try again later.',
                    RateLimited: 'Too many requests (429). Please try again later.',
                    NotFound: 'Content not found (404), it may have been removed from this source.',
                    NovelNotFound: 'Novel not found (404), it may have been removed from this source.',
                    ChapterNotFound: 'Chapter not found (404), it may have been removed from this source.',
                    AuthRequired: 'Authentication required. Please log in via WebView.',
                    EmptyContent: 'No readable content was found.',
                    InvalidResponse: 'Invalid response from source.',
                    NetworkError: 'Could not reach site, please try to open in webview.'
                };
                var allCodes = Object.keys(PluginError).map(function(k) { return PluginError[k]; });
                function createPluginError(code, opts) {
                    var msg = (opts && opts.message) || String(code || 'Plugin error');
                    var err = new Error(msg);
                    err.code = code;
                    if (opts && opts.status) err.status = opts.status;
                    if (opts && opts.url) err.url = opts.url;
                    return err;
                }
                function httpError(status, message, url) {
                    var code = status === 401 ? PluginError.AuthRequired
                        : (status === 403 || status === 503) ? PluginError.Cloudflare
                        : status === 404 ? PluginError.NotFound
                        : status === 429 ? PluginError.RateLimited
                        : PluginError.InvalidResponse;
                    return createPluginError(code, { status: status, message: message || ('HTTP ' + status + (url ? ' (' + url + ')' : '')), url: url });
                }
                function isChallengeHtml(html) {
                    if (!html) return false;
                    var lower = String(html).toLowerCase();
                    return lower.indexOf('just a moment...') !== -1 ||
                        lower.indexOf('attention required! | cloudflare') !== -1 ||
                        lower.indexOf('challenges.cloudflare.com') !== -1 ||
                        lower.indexOf('bot verification') !== -1;
                }
                function assertNoChallenge(html, reqUrl, finalUrl, message) {
                    if (isChallengeHtml(html)) {
                        throw createPluginError(PluginError.Cloudflare, { status: 403, message: message || ('Cloudflare challenge blocked ' + (finalUrl || reqUrl || '')), url: finalUrl || reqUrl });
                    }
                }
                modules['@libs/pluginError'] = {
                    PluginError: PluginError,
                    NovelStatus: modules['@libs/novelStatus'].NovelStatus,
                    createPluginError: createPluginError,
                    httpError: httpError,
                    checkResponse: function(res, opts) {
                        if (res && res.ok) return res;
                        if (opts && opts.search && res && res.status === 404) return res;
                        if (res && res.status === 404 && opts && opts.notFoundCode) {
                            throw createPluginError(opts.notFoundCode, { status: 404, message: opts.message, url: res.url });
                        }
                        throw httpError(res ? res.status : 0, opts && opts.message, res && res.url);
                    },
                    isChallengeHtml: isChallengeHtml,
                    assertNoChallenge: assertNoChallenge,
                    isPluginError: function(err) { return err instanceof Error && allCodes.indexOf(err.code) !== -1; }
                };
            })();
            modules['cheerio'] = { load: cheerioLoad, default: { load: cheerioLoad } };
            var isVoidElement = function(name) { return !!VOID_TAGS[String(name || '').toLowerCase()]; };
            modules['htmlparser2'] = {
                Parser: HtmlParser,
                isVoidElement: isVoidElement,
                default: { Parser: HtmlParser, isVoidElement: isVoidElement }
            };
            (function() {
                function D(input) {
                    if (!(this instanceof D)) return new D(input);
                    this.d = input === undefined ? new Date() : new Date(input);
                }
                D.prototype.valueOf = function() { return this.d.getTime(); };
                D.prototype.unix = function() { return Math.floor(this.d.getTime() / 1000); };
                D.prototype.toISOString = function() { return this.d.toISOString(); };
                D.prototype.toDate = function() { return new Date(this.d.getTime()); };
                D.prototype.isValid = function() { return !isNaN(this.d.getTime()); };
                D.prototype.format = function() { return this.d.toISOString(); };
                D.prototype.add = function(n, unit) {
                    var ms = { second: 1e3, minute: 6e4, hour: 36e5, day: 864e5, week: 6048e5 }[unit] || 0;
                    var out = new D(this.d.getTime() + n * ms);
                    if (unit === 'month') { out = new D(this.d.getTime()); out.d.setMonth(out.d.getMonth() + n); }
                    if (unit === 'year') { out = new D(this.d.getTime()); out.d.setFullYear(out.d.getFullYear() + n); }
                    return out;
                };
                D.prototype.subtract = function(n, unit) { return this.add(-n, unit); };
                var dayjs = function(input) { return new D(input); };
                dayjs.unix = function(s) { return new D(s * 1000); };
                dayjs.extend = function() { return dayjs; };
                modules['dayjs'] = dayjs;
            })();
            modules['urlencode'] = {
                encode: function(s) { return encodeURIComponent(s); },
                decode: function(s) { return decodeURIComponent(s); }
            };
            modules['qs'] = {
                stringify: function(obj) {
                    var parts = [];
                    for (var k in obj) {
                        if (obj.hasOwnProperty(k) && obj[k] !== undefined && obj[k] !== null) {
                            parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(obj[k]));
                        }
                    }
                    return parts.join('&');
                },
                parse: function(str) {
                    var out = {};
                    String(str || '').replace(/^\?/, '').split('&').forEach(function(pair) {
                        if (!pair) return;
                        var i = pair.indexOf('=');
                        var k = i < 0 ? pair : pair.slice(0, i);
                        var v = i < 0 ? '' : pair.slice(i + 1);
                        out[decodeURIComponent(k)] = decodeURIComponent(v.replace(/\+/g, ' '));
                    });
                    return out;
                }
            };

            globalThis.require = function(id) {
                if (Object.prototype.hasOwnProperty.call(modules, id)) return modules[id];
                console.warn('[LNReader iOS] Missing module: ' + id);
                return {};
            };

            function absUrl(plugin, raw) {
                if (!raw) return '';
                var s = String(raw).trim();
                if (/^https?:\/\//i.test(s)) return s;
                if (s.indexOf('//') === 0) return 'https:' + s;
                var site = String((plugin && plugin.site) || '').trim();
                if (!site) return s;
                if (site.charAt(site.length - 1) !== '/') site += '/';
                return site + s.replace(/^\/+/, '');
            }

            globalThis.__lnToPluginPath = function(plugin, key) {
                if (!key) return '';
                var s = String(key).trim();
                var site = String((plugin && plugin.site) || '').trim();
                if (site) {
                    var normalizedSite = site.replace(/\/+$/, '');
                    if (s.indexOf(normalizedSite) === 0) {
                        var rel = s.slice(normalizedSite.length);
                        return rel.charAt(0) === '/' ? rel.slice(1) : rel;
                    }
                }
                return s;
            };

            function parseStatus(status) {
                var s = String(status || '').trim().toLowerCase();
                if (s.indexOf('publishing finished') !== -1 || s.indexOf('publishing_finished') !== -1) return 4;
                if (s.indexOf('ongoing') !== -1 || s.indexOf('publishing') !== -1 || s.indexOf('serializing') !== -1) return 1;
                if (s.indexOf('completed') !== -1 || s.indexOf('complete') !== -1 || s.indexOf('finished') !== -1) return 2;
                if (s.indexOf('licensed') !== -1) return 3;
                if (s.indexOf('cancel') !== -1 || s.indexOf('dropped') !== -1) return 5;
                if (s.indexOf('hiatus') !== -1 || s.indexOf('hold') !== -1) return 6;
                return 0;
            }

            globalThis.__lnAdaptNovel = function(plugin, n) {
                if (!n) return { key: '', title: '' };
                return {
                    key: absUrl(plugin, n.path || n.url || ''),
                    title: String(n.name || n.title || ''),
                    cover: absUrl(plugin, n.cover || n.image || '')
                };
            };

            globalThis.__lnAdaptDetails = function(plugin, fallback, n) {
                var genres = [];
                if (Array.isArray(n.genres)) {
                    genres = n.genres.map(function(g) { return String(g).trim(); }).filter(Boolean);
                } else if (typeof n.genres === 'string' && n.genres.trim()) {
                    genres = n.genres.split(',').map(function(g) { return g.trim(); }).filter(Boolean);
                }
                return {
                    key: absUrl(plugin, n.path || n.url || fallback.key || ''),
                    title: String(n.name || n.title || fallback.title || ''),
                    artist: String(n.artist || fallback.artist || ''),
                    author: String(n.author || fallback.author || ''),
                    description: String(n.summary || n.description || fallback.description || ''),
                    genres: genres.length ? genres : (fallback.genres || []),
                    status: n.status ? parseStatus(n.status) : (fallback.status || 0),
                    cover: absUrl(plugin, n.cover || n.image || fallback.cover || '')
                };
            };

            globalThis.__lnAdaptChapter = function(plugin, c, idx) {
                if (!c) return { key: '', name: '' };
                var rawDate = c.releaseTime || c.date;
                var dateMs = 0;
                if (typeof rawDate === 'number' && isFinite(rawDate)) dateMs = Math.floor(rawDate);
                else if (typeof rawDate === 'string' && rawDate.trim()) {
                    var parsed = Date.parse(rawDate);
                    if (!isNaN(parsed)) dateMs = Math.floor(parsed);
                }
                var num = Number(c.chapterNumber);
                return {
                    key: absUrl(plugin, c.path || c.url || ''),
                    name: String(c.name || c.title || ('Chapter ' + (idx + 1))),
                    dateUpload: dateMs,
                    number: (!isNaN(num) && num >= 0) ? num : -1
                };
            };

            globalThis.__lnHtmlToPages = function(html) {
                if (!html) return [];
                var s = String(html);
                var pages = [];
                var block = s
                    .replace(/<script[\s\S]*?<\/script>/gi, '')
                    .replace(/<style[\s\S]*?<\/style>/gi, '')
                    .replace(/<\s*br\s*\/?>/gi, '\n')
                    .replace(/<\/\s*(p|div|li|h[1-6]|tr|blockquote)\s*>/gi, '\n')
                    .replace(/<img[^>]*src=["']([^"']+)["'][^>]*>/gi, '\n__IREADER_IMG__$1__IREADER_IMG__\n')
                    .replace(/<[^>]+>/g, '');
                var lines = block.split(/\r?\n/);
                for (var i = 0; i < lines.length; i++) {
                    var line = decodeEntities(lines[i]).trim();
                    if (!line) continue;
                    var imgMatch = line.match(/^__IREADER_IMG__(.+)__IREADER_IMG__$/);
                    if (imgMatch) {
                        pages.push({ type: 'ireader.core.source.model.ImageUrl', url: imgMatch[1].trim() });
                    } else {
                        pages.push({ type: 'ireader.core.source.model.Text', text: line });
                    }
                }
                return pages;
            };
        })();
    """.trimIndent()
}
