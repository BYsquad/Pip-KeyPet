export class Journal {
  constructor(kind, id) {
    this.kind = kind;
    this.id = id;
    this.rows = [];
    this.count = -1;
    this.hash = 2166136261;
  }
  accept(line) {
    const check = valid => { if (!valid) throw new Error('Журнал неполный, повторите выгрузку'); };
    if (line.startsWith('@J ')) {
      const parts = line.split(' ');
      check(parts[1] === this.kind && parts[2] === String(this.id));
      if (parts[3] === 'end') {
        check(parts.length === 5 && this.rows.length === this.count && parts[4] === String(this.hash));
        return true;
      }
      check(parts.length === 4 && this.count === -1 && /^\d+$/.test(parts[3]));
      this.count = Number(parts[3]);
      check(this.count <= (this.kind === 'B' ? 1024 : 1440));
      return false;
    }
    const fields = line.slice(3).split(' ');
    check(line.startsWith('@' + this.kind + ' ') && this.rows.length < this.count &&
      fields.length === (this.kind === 'B' ? 6 : 11) && fields.every(s => /^-?\d+$/.test(s)));
    if (this.kind === 'B') {
      if (this.rows.length) check(+fields[0] === ((this.seq + 1) >>> 0));
      this.seq = +fields[0];
    }
    for (const char of line + '\n') this.hash = Math.imul(this.hash ^ char.charCodeAt(0), 16777619) >>> 0;
    this.rows.push(line);
    return false;
  }
}
