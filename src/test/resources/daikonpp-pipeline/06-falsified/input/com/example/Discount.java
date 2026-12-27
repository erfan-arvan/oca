package com.example;

/** The last call breaks the documented contract, so invariants that state it are falsified. */
public class Discount {
  public static void main(String[] args) {
    System.out.println(discountedPrice(200, 10));
    System.out.println(discountedPrice(80, 0));
    System.out.println(discountedPrice(100, 150));
  }

  /**
   * Returns the price after a discount.
   *
   * @param price the price, never negative
   * @param percent the discount, between 0 and 100
   * @return the discounted price, never negative and at most the price
   */
  static int discountedPrice(int price, int percent) {
    return price - price * percent / 100;
  }
}
