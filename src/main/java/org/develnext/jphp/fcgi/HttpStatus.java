package org.develnext.jphp.fcgi;

/**
 * CGI {@code Status:} 头的短语表。
 *
 * <p>整张表是 2026-12-11 直连 {@code /run/php-fpm/www.sock}（php-fpm 8.5.12）逐码实测抓来的：
 * 用一个 {@code http_response_code((int)$_GET['c'])} 的探针脚本跑完 1xx–5xx 共 69 个码值，
 * 有短语的 47 个照抄进表，其余（含 102/103/207/208/226/418/419–425/427/430/449/450/507–510/599）
 * 发的是光秃秃的 {@code Status: NNN}。所以这必须是**照抄表**而不是查 IANA：
 * PHP 用的是自己那份上古常量表，证据是 413={@code Request Entity Too Large}、
 * 414={@code Request-URI Too Long}、416={@code Requested Range Not Satisfiable}
 * 这些早已被 RFC 改名的写法，以及 422（RFC 9110 有名字）在这里是裸码。
 *
 * <p>表外留空由调用方发裸码——nginx 只读前三个数字，补错短语对行为无益，
 * 只会在差分里制造"看起来像实现差异"的噪声。要扩表就先跑探针，把实测字符串贴进注释再加行。
 */
public final class HttpStatus {

    /** 码值 → 短语；返回 null 表示按实测口径只发数字。 */
    public static String phrase(int code) {
        switch (code) {
            case HttpResponse.STATUS_DEFAULT:
                return "OK";                        // 200 从不单独发出（实测无 Status 行），占位防误判
            case 100: return "Continue";
            case 101: return "Switching Protocols";
            case 201: return "Created";
            case 202: return "Accepted";
            case 203: return "Non-Authoritative Information";
            case 204: return "No Content";
            case 205: return "Reset Content";
            case 206: return "Partial Content";
            case 300: return "Multiple Choices";
            case 301: return "Moved Permanently";
            case 302: return "Found";                // 实测 hdrexit.php（Location 触发的隐式 302）
            case 303: return "See Other";
            case 304: return "Not Modified";
            case 305: return "Use Proxy";
            case 307: return "Temporary Redirect";
            case 308: return "Permanent Redirect";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 402: return "Payment Required";
            case 403: return "Forbidden";            // 实测 bad.txt 闸门 + nocolon.php
            case 404: return "Not Found";            // 实测 nope.php 闸门 + code404.php
            case 405: return "Method Not Allowed";
            case 406: return "Not Acceptable";
            case 407: return "Proxy Authentication Required";
            case 408: return "Request Timeout";
            case 409: return "Conflict";
            case 410: return "Gone";
            case 411: return "Length Required";
            case 412: return "Precondition Failed";
            case 413: return "Request Entity Too Large";
            case 414: return "Request-URI Too Long";
            case 415: return "Unsupported Media Type";
            case 416: return "Requested Range Not Satisfiable";
            case 417: return "Expectation Failed";
            case 426: return "Upgrade Required";
            case 428: return "Precondition Required";
            case 429: return "Too Many Requests";
            case 431: return "Request Header Fields Too Large";
            case 451: return "Unavailable For Legal Reasons";
            case 500: return "Internal Server Error";  // 实测 fatal.php（未捕获异常）
            case 501: return "Not Implemented";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            case 504: return "Gateway Timeout";
            case 505: return "HTTP Version Not Supported";
            case 506: return "Variant Also Negotiates";
            case 511: return "Network Authentication Required";
            default:  return null;
        }
    }

    private HttpStatus() {
    }
}
