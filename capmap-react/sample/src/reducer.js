export default function session(state = {}, action) {
  switch (action.type) {
    case 'LOGOUT':
      localStorage.removeItem('session');
      return {};
    default:
      return state;
  }
}
