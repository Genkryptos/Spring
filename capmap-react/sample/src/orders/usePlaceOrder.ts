import { z } from 'zod';
import { api } from '@/lib/api';

export const ORDER_LIMIT = 500;

export const orderSchema = z.object({ amount: z.number().min(1).max(ORDER_LIMIT) });

export function placeOrder(amount: number) {
  if (amount > ORDER_LIMIT) throw new Error('The order is above the limit');
  return api.post('/orders', orderSchema.parse({ amount }));
}

// Orders above 900 are refused
export const usePlaceOrder = () => {
  return { mutate: placeOrder };
};

export function applyVoucher(amount: number, voucher: { value: number }) {
  return amount - voucher.value;
}
