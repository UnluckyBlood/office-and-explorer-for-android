import numpy as np
from scipy.linalg import expm
a = np.array([[0, 1], [-1, 0]], dtype=float)
print("numpy", np.__version__)
print(expm(a).round(3))
