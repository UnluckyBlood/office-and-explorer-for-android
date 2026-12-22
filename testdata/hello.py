# Простой скрипт для проверки встроенного Python (Skulpt)
import math

def square(x):
    return x * x

print("Привет из Python!")
for i in range(1, 6):
    print("i =", i, " i^2 =", square(i))

print("Пи ≈", round(math.pi, 4))
values = [3, 1, 4, 1, 5, 9, 2, 6]
print("Сумма:", sum(values), "Максимум:", max(values))
