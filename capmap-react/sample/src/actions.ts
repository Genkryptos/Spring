const all: any[] = [];
const register = (a: any) => { all.push(a); return a; };

export const printOrder = register({ name: 'print', run: () => window.open('/print') });
