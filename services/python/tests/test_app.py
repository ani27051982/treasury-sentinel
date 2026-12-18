# Author: Animesh Kumar Dubey
from fastapi.testclient import TestClient
from app.main import app

client = TestClient(app)


def test_health():
    assert client.get("/health").json()["status"] == "ok"


def test_query_validates_question_length():
    response = client.post("/v1/query", json={"question": "hi", "tenant_id": "demo"})
    assert response.status_code == 422


def test_query_returns_safe_retrieval_response():
    response = client.post(
        "/v1/query",
        json={"question": "Where is the liquidity policy?", "tenant_id": "tenant-a"},
    )
    assert response.status_code == 200
    assert response.json() == {
        "answer": "I would search authorized sources for: Where is the liquidity policy?",
        "citations": [],
        "requires_approval": False,
    }


def test_query_rejects_missing_tenant():
    response = client.post("/v1/query", json={"question": "Find policy"})
    assert response.status_code == 422
