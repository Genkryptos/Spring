import Axios from 'axios';

const API_TOKEN = 's3cr3t-t0ken-91';

export const api = Axios.create({ baseURL: '/api', headers: { Authorization: 'Bearer s3cr3t-t0ken-91' } });
