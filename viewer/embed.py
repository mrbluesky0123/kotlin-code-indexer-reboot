"""graph.json 들을 viewer/index.html 에 박아 넣어 파일 하나로 열리는 HTML 을 만든다.
usage: python3 viewer/embed.py OUT.html "출처 설명" name=path.json ..."""
import json, sys, pathlib
out, prov, pairs = sys.argv[1], sys.argv[2], sys.argv[3:]
data = {k: json.loads(pathlib.Path(v).read_text()) for k, v in (p.split("=", 1) for p in pairs)}
js = "window.KCI_DATA=" + json.dumps(data, ensure_ascii=False) + ";window.KCI_PROV=" + json.dumps(prov, ensure_ascii=False) + ";"
js = js.replace("</", "<\\/")
html = pathlib.Path(__file__).with_name("index.html").read_text()
marker = "<script>\n{"
assert html.count(marker) == 1
pathlib.Path(out).write_text(html.replace(marker, "<script>" + js + "</script>\n" + marker))
print(out, sum(len(json.dumps(v)) for v in data.values()), "bytes of graph data")
