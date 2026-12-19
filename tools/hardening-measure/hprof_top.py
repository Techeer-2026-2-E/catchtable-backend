"""힙 덤프(HPROF)의 클래스별 객체 수와 얕은 크기 상위 목록. 사용: python3 hprof_top.py <heap.hprof> [상위 N]
JDK 없이 읽으려고 만든 최소 파서다(유지 크기는 계산하지 않는다). 크기는 본문 바이트 + 객체 헤더 16바이트 추정이다."""
import mmap, struct, sys, collections

TYPE = {2: None, 4: 1, 5: 2, 6: 4, 7: 8, 8: 1, 9: 2, 10: 4, 11: 8}  # 2 = 객체(id 크기)
PRIM = {4: 'boolean[]', 5: 'char[]', 6: 'float[]', 7: 'double[]', 8: 'byte[]', 9: 'short[]', 10: 'int[]', 11: 'long[]'}


def main(path, top):
    f = open(path, 'rb'); m = mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ)
    p = m.find(b'\0') + 1
    ids = struct.unpack('>I', m[p:p + 4])[0]; p += 12
    idf = '>Q' if ids == 8 else '>I'
    rid = lambda o: struct.unpack(idf, m[o:o + ids])[0]
    names, cls_name, inst_size = {}, {}, {}
    count, size = collections.Counter(), collections.Counter()
    end = len(m)
    while p < end:
        tag = m[p]; length = struct.unpack('>I', m[p + 5:p + 9])[0]; body = p + 9; p = body + length
        if tag == 0x01:
            names[rid(body)] = m[body + ids:p].decode('utf-8', 'replace')
        elif tag == 0x02:
            cls_name[rid(body + 4)] = rid(body + 8 + ids)
        elif tag in (0x0C, 0x1C):
            q = body
            while q < p:
                t = m[q]; q += 1
                if t == 0xFF or t == 0x05 or t == 0x07: q += ids
                elif t == 0x01: q += 2 * ids
                elif t in (0x02, 0x03, 0x08): q += ids + 8
                elif t in (0x04, 0x06): q += ids + 4
                elif t == 0x20:
                    cid = rid(q); q += 7 * ids + 4
                    inst_size[cid] = struct.unpack('>I', m[q:q + 4])[0]; q += 4
                    n = struct.unpack('>H', m[q:q + 2])[0]; q += 2
                    for _ in range(n):
                        ty = m[q + 2]; q += 3 + (TYPE[ty] or ids)
                    n = struct.unpack('>H', m[q:q + 2])[0]; q += 2
                    for _ in range(n):
                        ty = m[q + ids]; q += ids + 1 + (TYPE[ty] or ids)
                    n = struct.unpack('>H', m[q:q + 2])[0]; q += 2 + n * (ids + 1)
                elif t == 0x21:
                    cid = rid(q + ids + 4); ln = struct.unpack('>I', m[q + 2 * ids + 4:q + 2 * ids + 8])[0]
                    q += 2 * ids + 8 + ln; count[cid] += 1; size[cid] += ln + 16
                elif t == 0x22:
                    n = struct.unpack('>I', m[q + ids + 4:q + ids + 8])[0]; cid = rid(q + ids + 8)
                    q += 2 * ids + 8 + n * ids; count[cid] += 1; size[cid] += n * ids + 16
                elif t == 0x23:
                    n = struct.unpack('>I', m[q + ids + 4:q + ids + 8])[0]; ty = m[q + ids + 8]
                    q += ids + 9 + n * TYPE[ty]; key = PRIM[ty]; count[key] += 1; size[key] += n * TYPE[ty] + 16
                else:
                    raise SystemExit(f'알 수 없는 힙 하위 레코드 0x{t:02x} @ {q - 1}')
    label = lambda k: k if isinstance(k, str) else names.get(cls_name.get(k), hex(k)).replace('/', '.')
    total = sum(size.values())
    print(f'objects={sum(count.values()):,} shallow_bytes={total:,}')
    print(f'{"rank":>4} {"bytes":>14} {"share":>6} {"count":>10}  class')
    for i, (k, b) in enumerate(size.most_common(top), 1):
        print(f'{i:>4} {b:>14,} {b / total:>6.1%} {count[k]:>10,}  {label(k)}')


if __name__ == '__main__':
    main(sys.argv[1], int(sys.argv[2]) if len(sys.argv) > 2 else 25)
