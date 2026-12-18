# Author: Animesh Kumar Dubey
from fastapi.testclient import TestClient
from app.main import app

client = TestClient(app)

def test_health():
    assert client.get("/health").json()["status"] == "ok"

def test_query_validates_question_length():
    response = client.post("/v1/query", json={"question":"hi", "tenant_id":"demo"})
    assert response.status_code == 422
